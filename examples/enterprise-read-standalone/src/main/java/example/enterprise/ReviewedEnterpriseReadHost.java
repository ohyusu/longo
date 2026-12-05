package example.enterprise;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.*;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import java.net.InetSocketAddress;
import java.util.*;
import javax.sql.DataSource;

/**
 * Compiled production composition example. All qualification, evidence, model and policy inputs
 * are supplied by the existing trusted Host; this class creates no approval or fixture qualification.
 * Use ManagedServiceMain.run(returnedLaunch) for its confirmed borrower-before-resource shutdown.
 */
public final class ReviewedEnterpriseReadHost {
    private ReviewedEnterpriseReadHost() { }

    /** The source DataSource is borrowed; its enterprise owner closes it after this launch has stopped. */
    public static ManagedServiceLaunch launch(ManagedApplications.Prepared original,
            ManagedApplicationFactory factory, ManagedApplicationFactory.Credentials credentials,
            ManagedApplicationAccess access, ScopeContext scope, String executionScope, DataSource source,
            byte[] inboxKey, MaterialProtection protection, EffectiveProfile originalProfile,
            MeasuredRuntime actualRuntime, RuntimeQualificationReader qualification,
            String originalCompatibilityRef, String originalDeploymentEvidenceRef, InetSocketAddress listener) throws Exception {
        ManagedApplications.Opened opened = ManagedApplications.open(original, factory, credentials, scope);
        try {
            var reads = ManagedApplications.onlineAccess(List.of(opened), access);
            var registered = RegisteredManagedExecutionHost.createReviewedWithOnlineReads(
                    List.of(opened.publication()), reads, executionScope, scope, actualRuntime, qualification,
                    Map.of(original.releaseRef(), originalCompatibilityRef),
                    Map.of(original.releaseRef(), originalDeploymentEvidenceRef));
            ControlAuthorization controls = (actor, owner, action) -> access.currentOwner(actor, owner)
                    .filter(value -> value.tenant().equals(scope.tenantId()) && value.application().equals(scope.applicationId())
                            && value.actor().equals(actor) && value.ownerBindingRef().equals(owner))
                    .map(value -> value.permissions().contains(SessionPrincipal.Permission.valueOf(action.name()))).orElse(false);
            var settings = new SessionContractSettings(originalProfile, original.releaseRef(),
                    protection.identity().storageNamespaceRef(), 16, 1024, 1024, registered.catalog(), controls,
                    InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    reads, registered.runtime());
            String runtimeArtifact = OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7);
            var domain = ManagedDomain.of(DomainKey.of(scope.tenantId(), scope.applicationId()), executionScope, source,
                    inboxKey, registered.catalog(), runtimeArtifact, PostgresDurableAgentApplication.Settings.defaults(),
                    settings, builder -> {}, registered.runtime()).withReleaseAdmissionPolicy(Set.of(original.releaseRef()));
            return new ManagedServiceLaunch(List.of(domain), 1, token -> access.authenticate(token)
                    .filter(value -> value.tenant().equals(scope.tenantId()) && value.application().equals(scope.applicationId())),
                    listener, 16, 128, opened).withManagementAuthenticator(token -> access.authenticateManagement(token)
                    .filter(value -> value.tenant().equals(scope.tenantId()) && value.application().equals(scope.applicationId())));
        } catch (Exception | Error failure) {
            try { opened.close(); }
            catch (Exception | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
}
