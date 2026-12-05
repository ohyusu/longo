package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;

/**
 * Exact canonical typed material. This is evidence data, not authentication or current permission.
 * @hidden
 */
public sealed interface Material
        permits ReleaseManifest, CommandTrust, RefundIntent, SessionBinding, CommandMaterial, StepMaterial,
        PreparedOperation, ApprovalFact, InvocationAuthority, RuntimeDescriptor, RuntimeCompatibility, RuntimeAttestation,
        DispatchEvidence, RefundResult, TargetReceipt, BusinessReceipt, StorageHeader, NativeAdoptionEvidence, ApprovalPolicyMaterial {
    String schema();

    CanonicalMaterial value();

    default String digest() {
        return value().digest();
    }

    default byte[] bytes() {
        return value().bytes();
    }
}
