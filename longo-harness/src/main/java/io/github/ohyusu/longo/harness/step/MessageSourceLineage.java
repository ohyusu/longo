package io.github.ohyusu.longo.harness.step;
import java.util.HashSet;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;
import java.util.Objects;
/** Original owned entry identity, never caller metadata. safeToOmit is an owner proof,
 * including effect safety for a complete settled READ group. */
public record MessageSourceLineage(MessageId messageId,String messageDigest,String materialRef,
        List<MemoryClaimVersion> claims,boolean current,boolean safeToOmit) {
    /**
     * Copies the owner's original message-lineage facts and validates their bounded shape.
     * The current and omission flags remain owner-supplied proofs, not conclusions inferred from metadata.
     *
     * @param messageId original message identity
     * @param messageDigest digest of the exact original message
     * @param materialRef digest of the original owned entry material
     * @param claims at most 128 distinct Memory claim versions used by this message
     * @param current owner's current-use result; a message without Memory claims must remain current
     * @param safeToOmit owner proof that omission is safe, including complete settled READ-group effect checks
     * @throws IllegalArgumentException if a digest, claim bound, or current-use declaration is invalid
     */
    public MessageSourceLineage {
        Objects.requireNonNull(messageId); messageDigest=WireScalars.digest(messageDigest,"messageDigest");
        materialRef=WireScalars.digest(materialRef,"entryMaterial"); claims=List.copyOf(claims);
        if (claims.size()>128 || new HashSet<>(claims).size()!=claims.size()) throw new IllegalArgumentException("Claim lineage bound");
        if (claims.isEmpty() && !current) throw new IllegalArgumentException("Independent message cannot be invalidated by Memory");
    }
}
