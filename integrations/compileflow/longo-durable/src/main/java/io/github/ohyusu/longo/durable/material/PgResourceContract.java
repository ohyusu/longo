package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record PgResourceContract(ImplementationDescriptor resolver, SchemaContent contract, String credentialSlot)
        implements ResourceContract {
    public String kind() {
        return "PG_REFUND_TARGET_V1";
    }

    /**
     * Declares exact PostgreSQL refund-target resolution without resolving a handle or credential.
     *
     * @param resolver implementation that resolves the configured target handle
     * @param contract schema and content reference for the exact resolver contract
     * @param credentialSlot published credential slot used by that resolver
     */
    public PgResourceContract {
        resolver = Objects.requireNonNull(resolver, "resolver");
        contract = Objects.requireNonNull(contract, "contract");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
    }

    /**
     * Reads canonical PostgreSQL refund resource contract bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the PostgreSQL refund resource contract
     * @return the immutable PostgreSQL refund resource contract after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static PgResourceContract read(byte[] bytes) {
        return MaterialValues.read(bytes, null, PgResourceContract::from);
    }

    /**
     * Reads and optionally checks the digest of canonical PostgreSQL refund resource contract bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the PostgreSQL refund resource contract
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable PostgreSQL refund resource contract after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static PgResourceContract read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PgResourceContract::from);
    }

    static PgResourceContract from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("kind", "resolver", "contract", "credentialSlot"));
        MaterialValues.same("PG_REFUND_TARGET_V1", MaterialValues.string(f.get("kind")), "kind");
        return new PgResourceContract(ImplementationDescriptor.from(f.get("resolver")), SchemaContent.from(f.get("contract")),
                MaterialValues.string(f.get("credentialSlot")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "PG_REFUND_TARGET_V1", "resolver", resolver, "contract", contract,
                "credentialSlot", credentialSlot);
    }

    @Override
    public String toString() {
        return "PgResourceContract[redacted]";
    }
}
