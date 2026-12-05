package io.github.ohyusu.longo.producthost.provider;

/**
 * Product-owned ServiceLoader boundary for optional Provider packs.
 * Implementations live in separate artifacts and are never required by the
 * native DeepSeek product path.
 */
public interface ProductProviderFactory {
    /**
     * @return the exact lower-case Provider identity supplied by this pack
     */
    String providerId();

    /**
     * Declares the transport capabilities that can be selected before a
     * Provider client is constructed. Implementations must keep this method
     * pure: Product Host uses it while admitting and recovering a task.
     *
     * <p>Unknown packs safely remain on the universally supported JSON-schema
     * contract. A pack may opt in only when its selected endpoint has a stable,
     * server-validated transport contract.</p>
     */
    default ProductModelCapabilityProfile capabilityProfile(ProductProviderConfiguration configuration) {
        return ProductModelCapabilityProfile.unknown();
    }

    /**
     * Creates one task-owned Provider model from host configuration.
     */
    ProductModelHandle create(ProductProviderConfiguration configuration);
}
