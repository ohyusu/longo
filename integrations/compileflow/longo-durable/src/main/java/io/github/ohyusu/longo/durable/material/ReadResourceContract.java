package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ReadResourceContract(ImplementationDescriptor resolver, SchemaContent contract, String credentialSlot)
        implements ResourceContract {
    public String kind() {
        return "READ_RESOURCE";
    }

    /**
     * Declares exact read-resource resolution without opening the resource or resolving a secret.
     *
     * @param resolver implementation that resolves the actual read handle
     * @param contract schema and content reference for the exact read-resource contract
     * @param credentialSlot published credential slot used by the resolver
     */
    public ReadResourceContract {
        resolver = Objects.requireNonNull(resolver, "resolver");
        contract = Objects.requireNonNull(contract, "contract");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
    }

    /**
     * Reads canonical read-resource contract bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read-resource contract
     * @return the immutable read-resource contract after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ReadResourceContract read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ReadResourceContract::from);
    }

    /**
     * Reads and optionally checks the digest of canonical read-resource contract bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read-resource contract
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable read-resource contract after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ReadResourceContract read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ReadResourceContract::from);
    }

    static ReadResourceContract from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("kind", "resolver", "contract", "credentialSlot"));
        MaterialValues.same("READ_RESOURCE", MaterialValues.string(f.get("kind")), "kind");
        return new ReadResourceContract(ImplementationDescriptor.from(f.get("resolver")), SchemaContent.from(f.get("contract")),
                MaterialValues.string(f.get("credentialSlot")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "READ_RESOURCE", "resolver", resolver, "contract", contract,
                "credentialSlot", credentialSlot);
    }

    @Override
    public String toString() {
        return "ReadResourceContract[redacted]";
    }
}
