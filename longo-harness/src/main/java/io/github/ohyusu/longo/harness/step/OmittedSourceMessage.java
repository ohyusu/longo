package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
/** Payload-free reason for a verified pure-deletion projection. */
public record OmittedSourceMessage(MessageId messageId,String messageDigest,String materialRef,String reasonCode) {
    /**
     * Retains the original identities and reason for a verified omission without its payload.
     *
     * @param messageId original omitted message identity
     * @param messageDigest digest of the exact omitted message
     * @param materialRef digest of its original entry material
     * @param reasonCode nonblank bounded reason, at most 128 characters
     * @throws IllegalArgumentException if an identity digest or reason is malformed
     */
    public OmittedSourceMessage {
        Objects.requireNonNull(messageId); messageDigest=WireScalars.digest(messageDigest,"messageDigest");
        materialRef=WireScalars.digest(materialRef,"entryMaterial");
        reasonCode=ApiValues.requireText(reasonCode,"reasonCode",128);
    }
}
