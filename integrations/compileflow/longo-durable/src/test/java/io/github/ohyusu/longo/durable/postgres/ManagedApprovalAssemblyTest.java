package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.Proxy;
import java.util.Objects;
import java.util.Optional;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Assembly checks before opening a database or admitting any Session. */
class ManagedApprovalAssemblyTest {
    private static final ScopeContext SCOPE = new ScopeContext("authority", "tenant", "application");
    private static final String RELEASE = "sha256:" + "a".repeat(64);

    @Test void workspaceProfileSelectsItsExactRuntimeAndRetainsAllIdentityGates() throws Exception {
        var runtime = workspace();
        var profile = workspaceProfile();
        assertDoesNotThrow(() -> check(settings(profile, runtime, runtime, runtime), runtime));
        var other = workspace();
        assertThrows(IllegalArgumentException.class, () -> check(settings(profile, other, runtime, runtime), runtime));
        assertThrows(IllegalArgumentException.class, () -> check(settings(profile, runtime, other, runtime), runtime));
        assertThrows(IllegalArgumentException.class, () -> check(settings(profile, runtime, runtime, other), runtime));
    }

    @Test void refundAndWorkspaceAuthoritiesCannotBeSubstitutedForEachOther() throws Exception {
        var refund = refund();
        var workspace = workspace();
        var strong = profile("effective-pg-trusted-write.json");
        assertDoesNotThrow(() -> check(settings(strong, refund, refund, refund), refund));
        assertThrows(IllegalArgumentException.class,
                () -> check(settings(workspaceProfile(), refund, refund, refund), refund));
        assertThrows(IllegalArgumentException.class,
                () -> check(settings(strong, workspace, workspace, workspace), workspace));
    }

    @Test void genericReadRuntimeCannotAcquireApprovalThroughDelegatedResolvers() throws Exception {
        var generic = new PostgresManagedRuntime(host(ManagedExecutionHost.class));
        var workspace = workspace();
        assertThrows(IllegalArgumentException.class,
                () -> check(settings(workspaceProfile(), generic, workspace, workspace), generic));
        assertThrows(IllegalArgumentException.class,
                () -> check(settings(workspaceProfile(), workspace, workspace, workspace), null));
    }

    @Test void readAndUnregisteredModesKeepTheirOriginalBoundary() throws Exception {
        var read = profile("effective-pg-session.json");
        var generic = new PostgresManagedRuntime(host(ManagedExecutionHost.class));
        assertDoesNotThrow(() -> check(settings(read, generic, InteractionMaterialResolver.UNAVAILABLE,
                EffectDisclosure.DENY), generic));
        assertDoesNotThrow(() -> check(null, null));
        assertThrows(IllegalArgumentException.class, () -> check(null, generic));
        var workspace = workspace();
        assertThrows(IllegalArgumentException.class, () -> check(settings(read, workspace, workspace, workspace), workspace));
        var refund = refund();
        assertThrows(IllegalArgumentException.class, () -> check(settings(read, refund, refund, refund), refund));
        var unprotected = new SessionContractSettings(read, RELEASE, "source-materials", 1, 1, 1,
                ref -> Optional.empty(), (actor, owner, action) -> false, InteractionAuthorization.DENY,
                InteractionMaterialResolver.UNAVAILABLE, Optional.empty(), EffectDisclosure.DENY, generic);
        assertThrows(IllegalArgumentException.class, () -> check(unprotected, generic));
    }

    private static void check(SessionContractSettings settings, PostgresManagedRuntime runtime) {
        PostgresDurableAgentApplication.requireManagedRuntime(settings, runtime);
    }

    private static SessionContractSettings settings(EffectiveProfile profile, SessionBindingResolver bindings,
            InteractionMaterialResolver interactions, EffectDisclosure disclosure) {
        return new SessionContractSettings(profile, RELEASE, "source-materials", 1, 1, 1,
                ref -> Optional.empty(), (actor, owner, action) -> false, InteractionAuthorization.DENY,
                interactions, Optional.of(protection()), disclosure, bindings);
    }

    private static MaterialProtection protection() {
        var key = new MaterialEnvelope.KeyMaterial("test-keys", "1", new SecretKeySpec(new byte[32], "AES"));
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity("source-materials", SCOPE), key,
                MaterialEnvelope.KeyRing.of(key));
    }

    private static PostgresManagedWorkspaceRuntime workspace() {
        return new PostgresManagedWorkspaceRuntime(host(ManagedWorkspaceHost.class));
    }

    private static PostgresManagedRefundRuntime refund() {
        DataSource database = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                    throw new AssertionError("Assembly validation must not open a database");
                });
        var target = new PostgresRefundAuthority(database, SCOPE, "account", SCOPE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "credential", "vault", "logical", "audience"),
                protection(), 1);
        return new PostgresManagedRefundRuntime(host(ManagedRefundHost.class), target);
    }

    private static <T> T host(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sourceScope" -> SCOPE;
                    case "securityAuthority" -> new SecurityAuthority("iam", "test");
                    case "executor" -> new ActorRef("iam", "worker", ActorRef.Kind.SERVICE);
                    default -> throw new AssertionError("Unexpected Host call: " + method.getName());
                }));
    }

    private static EffectiveProfile workspaceProfile() throws Exception {
        var fork = EffectiveProfile.withSessionForks(profile("effective-pg-session.json"),
                EffectiveProfile.ForkLimits.standard());
        return EffectiveProfile.withWorkspaceOperations(fork, 2);
    }

    private static EffectiveProfile profile(String name) throws Exception {
        try (var stream = ManagedApprovalAssemblyTest.class.getResourceAsStream("/profile-contract/" + name)) {
            return ProfileReaderV1.readEffective(Objects.requireNonNull(stream).readAllBytes(), 1_048_576);
        }
    }
}
