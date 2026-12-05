package io.github.ohyusu.longo.extension;

/**
 * Logical identity declared by a native Extension author.
 */
public record ExtensionDescriptor(String id, String version) {
    /**
     * Validates a stable namespaced identity and bounded version.
     *
     * @param id stable author-declared namespace
     * @param version bounded author-declared version
     */
    public ExtensionDescriptor {
        id = ExtensionValues.requireId(id, "id");
        version = ExtensionValues.requireText(version, "version", 128);
    }
}
