package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.material.RuntimeAttestation;
import io.github.ohyusu.longo.durable.material.RuntimeCompatibility;
import io.github.ohyusu.longo.durable.material.RuntimeDescriptor;
import java.io.InputStream;
import java.util.Objects;

/** Trusted immutable material and artifact access, independent of any target write authority. @hidden */
public interface ManagedMaterialHost {
    byte[] content(String digest, String expectedSchema);
    InputStream openArtifact(String digest);
    void retainArtifact(String digest, long verifiedLength, TurnRef owner);

    /** Measured runtime and its exact retained qualification; never inferred from a publication declaration. */
    record RuntimeEvidence(RuntimeAttestation attestation, RuntimeCompatibility compatibility,
            RuntimeDescriptor descriptor) {
        public RuntimeEvidence {
            Objects.requireNonNull(attestation);
            Objects.requireNonNull(compatibility);
            Objects.requireNonNull(descriptor);
        }
    }
}
