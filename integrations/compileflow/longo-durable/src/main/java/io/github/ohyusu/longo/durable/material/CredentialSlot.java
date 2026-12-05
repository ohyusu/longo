package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record CredentialSlot(SchemaContent resolverContract, String audience, List<RequiredActions> requiredActions) {
    /**
     * Actions the slot's resolved credential must support at its declared audience.
     */
    public enum RequiredActions {
        /** Invoke model inference. */
        MODEL_INFER,
        /** Read a bound resource. */
        READ_RESOURCE,
        /** Execute the target business operation. */
        TARGET_EXECUTE,
        /** Reconcile the original target operation's outcome. */
        TARGET_RECONCILE,
        /** Register the original approval with the target authority. */
        TARGET_REGISTER_APPROVAL
    }

    /**
     * Validates the resolver contract and audience and retains a canonical, nonempty action set.
     *
     * @param resolverContract schema and content identity of the credential resolver contract
     * @param audience opaque intended recipient identity
     * @param requiredActions unique actions required from the resolved credential
     */
    public CredentialSlot {
        resolverContract = Objects.requireNonNull(resolverContract, "resolverContract");
        audience = WireScalars.opaqueRef(audience, "audience");
        requiredActions = MaterialValues.list(requiredActions, 1, 5, true, item -> Objects.requireNonNull(item, "item"));
    }

    /**
     * Decodes a credential slot's resolver, audience and action requirements.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated slot requirements; no credential or permission is acquired
     */
    public static CredentialSlot read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CredentialSlot::from);
    }

    /**
     * Decodes a credential slot's resolver, audience and action requirements and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated slot requirements; no credential or permission is acquired
     */
    public static CredentialSlot read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CredentialSlot::from);
    }

    static CredentialSlot from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("resolverContract", "audience", "requiredActions"));
        return new CredentialSlot(SchemaContent.from(f.get("resolverContract")),
                MaterialValues.string(f.get("audience")),
                MaterialValues.array(f.get("requiredActions"), true, item -> MaterialValues.enumeration(item,
                        RequiredActions.class)));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("resolverContract", resolverContract, "audience", audience, "requiredActions",
                requiredActions);
    }

    @Override
    public String toString() {
        return "CredentialSlot[redacted]";
    }
}
