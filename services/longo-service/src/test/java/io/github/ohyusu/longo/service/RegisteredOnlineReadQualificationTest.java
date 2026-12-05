package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedExecutionHost;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Business authority can differ only where the exact original online contract says so. */
class RegisteredOnlineReadQualificationTest {
    private static final ScopeContext SOURCE = new ScopeContext("source-authority", "tenant", "application");
    private static final String DIGEST = "sha256:" + "a".repeat(64);

    @Test void explicitOnlineContractKeepsItsOwnBusinessAuthority() {
        byte[] bytes = contract("business-api", "merchant", "analytics", "daily-sales");
        assertDoesNotThrow(() -> RegisteredManagedExecutionHost.requireResourceScope(binding("business-api", "merchant", "analytics"),
                resource(bytes, ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA), bytes, SOURCE));
    }

    @Test void staticResourcesKeepOriginalSourceAuthorityConstraint() {
        byte[] bytes = contract("business-api", "merchant", "analytics", "daily-sales");
        var staticResource = resource(bytes, "static-resource/v1");
        assertThrows(IllegalArgumentException.class, () -> RegisteredManagedExecutionHost.requireResourceScope(
                binding("business-api", "merchant", "analytics"), staticResource, null, SOURCE));
        assertDoesNotThrow(() -> RegisteredManagedExecutionHost.requireResourceScope(
                binding("source-authority", "merchant", "analytics"), staticResource, null, SOURCE));
    }

    @Test void onlineBindingCannotSubstituteAnotherAuthorityAccountOrNamespace() {
        byte[] bytes = contract("business-api", "merchant", "analytics", "daily-sales");
        var original = resource(bytes, ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA);
        for (var wrong : List.of(binding("other-api", "merchant", "analytics"),
                binding("business-api", "other-merchant", "analytics"), binding("business-api", "merchant", "private")))
            assertThrows(IllegalArgumentException.class,
                    () -> RegisteredManagedExecutionHost.requireResourceScope(wrong, original, bytes, SOURCE));
    }

    @Test void originalBytesAndTenantAreCheckedBeforeAnyQualificationCanBeUsed() {
        byte[] bytes = contract("business-api", "merchant", "analytics", "daily-sales");
        var original = resource(bytes, ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA);
        assertThrows(IllegalArgumentException.class, () -> RegisteredManagedExecutionHost.requireResourceScope(
                binding("business-api", "merchant", "analytics"), original,
                contract("business-api", "merchant", "analytics", "private-report"), SOURCE));
        assertThrows(IllegalArgumentException.class, () -> RegisteredManagedExecutionHost.requireResourceScope(
                binding("business-api", "merchant", "analytics"), original, bytes,
                new ScopeContext("source-authority", "other-tenant", "application")));
    }

    @Test void exactDeclaredCredentialCannotBeReplacedUnderTheSameResourceName() {
        byte[] bytes = contract("business-api", "merchant", "analytics", "daily-sales");
        ResourceBinding wrong = new ResourceBinding("report", "business-api", "tenant", "application", "merchant",
                "analytics", "credential", new CredentialRef("secret-authority", "other-key"), DIGEST, "business-api");
        var original = resource(bytes, ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA);
        assertThrows(IllegalArgumentException.class, () -> RegisteredManagedExecutionHost.requireResourceScope(
                wrong, original, bytes, SOURCE));
    }

    private static ResourceBinding binding(String authority, String account, String namespace) {
        return new ResourceBinding("report", authority, "tenant", "application", account, namespace,
                "credential", new CredentialRef("secret-authority", "report-key"), DIGEST, authority);
    }
    private static ReadResourceContract resource(byte[] bytes, String schema) {
        String digest;
        try { digest = "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        return new ReadResourceContract(new ImplementationDescriptor("factory-artifact", "example.Factory", "online-read.v1"),
                new SchemaContent(schema, 1, "exact-json", new Blob(digest, bytes.length, "application/json")), "credential");
    }
    private static byte[] contract(String authority, String account, String namespace, String id) {
        return InternalMaterialCodec.encode(Map.of("kind", "CURRENT_BOUND_ONLINE_RESOURCE", "resourceId", "report",
                "description", "One bounded report", "disclosure", "CURRENT_EXACT_TARGET_RESOURCE", "adoption", "CURRENT_RESOURCE_ACCESS",
                "target", Map.of("kind", "REPORT", "authorityId", authority, "accountId", account, "namespace", namespace,
                        "resourceId", id, "credential", Map.of("authorityId", "secret-authority", "logicalId", "report-key"))), 65536).bytes();
    }
}
