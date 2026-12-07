package io.github.ohyusu.longo.api.content;

import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Identity and bounded data for a resource without implicit resolution or I/O.
 *
 * <p>A descriptor is data presented to a Provider. It is not permission to
 * open a local path, fetch a URI, refresh an expired reference, or substitute a
 * same-named current resource during replay. The Host or adapter that accepts a
 * descriptor remains responsible for authorization and supported projection.</p>
 */
public sealed interface ResourceDescriptor
        permits ResourceDescriptor.Embedded, ResourceDescriptor.Reference, ResourceDescriptor.ProviderOwned {
    /**
     * {@return normalized media type used for fail-closed Provider projection}
     */
    String mediaType();

    /**
     * {@return optional bounded display/file name; never a filesystem path authority}
     */
    Optional<String> name();

    /**
     * Creates an immutable embedded resource.
     *
     * @param mediaType exact media type
     * @param data resource bytes copied on ingress
     * @param name optional display/file name
     * @return immutable embedded descriptor
     */
    static Embedded embedded(String mediaType, byte[] data, Optional<String> name) {
        return new Embedded(mediaType, data, name);
    }

    /**
     * Creates an immutable embedded resource without a name.
     *
     * @param mediaType exact media type
     * @param data resource bytes copied on ingress
     * @return immutable embedded descriptor
     */
    static Embedded embedded(String mediaType, byte[] data) {
        return embedded(mediaType, data, Optional.empty());
    }

    /**
     * Embedded bytes owned by the immutable message snapshot.
     */
    final class Embedded implements ResourceDescriptor {
        private static final int MAX_BYTES = 16 * 1_024 * 1_024;
        private final String mediaType;
        private final byte[] data;
        private final Optional<String> name;

        private Embedded(String mediaType, byte[] data, Optional<String> name) {
            this.mediaType = ContentValues.mediaType(mediaType);
            Objects.requireNonNull(data, "data");
            if (data.length > MAX_BYTES) {
                throw new IllegalArgumentException("embedded resource must contain at most 16777216 bytes");
            }
            this.data = data.clone();
            this.name = ContentValues.name(name);
        }

        @Override
        public String mediaType() {
            return mediaType;
        }

        /**
         * {@return a defensive copy of the embedded bytes}
         */
        public byte[] data() {
            return data.clone();
        }

        /**
         * Returns the length of the owned resource without copying its contents.
         * @return exact embedded byte length
         */
        public int byteLength() {
            return data.length;
        }

        @Override
        public Optional<String> name() {
            return name;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Embedded that && mediaType.equals(that.mediaType)
                    && Arrays.equals(data, that.data) && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(mediaType, name) + Arrays.hashCode(data);
        }

        @Override
        public String toString() {
            return "Embedded[mediaType=" + mediaType + ", bytes=" + data.length + ", named=" + name.isPresent() + ']';
        }
    }

    /**
     * Authorized external locator captured for one request.
     *
     * <p>The locator does not claim that mutable remote bytes are content-pinned.
     * A Host requiring exact bytes must resolve and verify them before creating an
     * {@link Embedded} descriptor, or upload them and use {@link ProviderOwned}.</p>
     *
     * @param uri absolute locator; the Kernel never dereferences it
     * @param mediaType exact media type
     * @param expiresAt optional authority expiry instant
     * @param name optional display/file name
     */
    record Reference(URI uri, String mediaType, Optional<Instant> expiresAt, Optional<String> name)
            implements ResourceDescriptor {
        /**
         * Validates locator identity without resolving it.
         *
         * @param uri absolute locator; the Kernel never dereferences it
         * @param mediaType exact media type
         * @param expiresAt optional authority expiry instant
         * @param name optional display/file name
         */
        public Reference {
            Objects.requireNonNull(uri, "uri");
            if (!uri.isAbsolute()) {
                throw new IllegalArgumentException("resource reference URI must be absolute");
            }
            mediaType = ContentValues.mediaType(mediaType);
            expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
            name = ContentValues.name(name);
        }
    }

    /**
     * Resource identity whose bytes remain owned by one explicit Provider.
     *
     * @param providerId stable Provider namespace
     * @param resourceId opaque Provider resource identity
     * @param mediaType exact media type
     * @param name optional display/file name
     */
    record ProviderOwned(String providerId, String resourceId, String mediaType, Optional<String> name)
            implements ResourceDescriptor {
        /**
         * Validates bounded Provider identity without treating it as a URI.
         *
         * @param providerId stable Provider namespace
         * @param resourceId opaque Provider resource identity
         * @param mediaType exact media type
         * @param name optional display/file name
         */
        public ProviderOwned {
            providerId = ContentValues.providerIdentity(providerId, "providerId", 256);
            resourceId = ContentValues.providerIdentity(resourceId, "resourceId", 1_024);
            mediaType = ContentValues.mediaType(mediaType);
            name = ContentValues.name(name);
        }
    }
}
