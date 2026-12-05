package io.github.ohyusu.longo.service;

import java.util.function.Supplier;
import io.github.ohyusu.longo.api.management.ManagementError;
import io.github.ohyusu.longo.api.management.ManagementError.AdmissionKnowledge;
import io.github.ohyusu.longo.api.management.ManagementError.Code;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicyUpdate;
import io.github.ohyusu.longo.api.management.ReleaseExecutionRevocationRequest;
import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresReleaseAdmissionPolicies;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.http.ManagementEndpoint.Request;
import io.github.ohyusu.longo.http.ManagementEndpoint.Response;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.util.function.BooleanSupplier;

/**
 * Management projection over the original source transaction and protected material store.
 */
final class ManagedManagementEndpoint {
    private ManagedManagementEndpoint() {
    }

    static Response forbidden(Request request) {
        return rejected(403, Code.FORBIDDEN, request);
    }

    static Response notFound(Request request) {
        return rejected(404, Code.NOT_FOUND, request);
    }

    static Response handle(PostgresDurableAgentApplication application, ManagementPrincipal principal, Request request,
            BooleanSupplier currentAuthority,
            Supplier<ReleaseDependencies.ServiceState> serviceState) {
        ReleaseAdmissionPolicyUpdate update = null;
        ReleaseExecutionRevocationRequest revocation = null;
        try {
            switch (request.operation()) {
                case REPLACE_POLICY -> update = ManagementCodec.readUpdate(request.body().orElseThrow());
                case REVOKE_RELEASE_EXECUTION -> revocation = ManagementCodec.readRevocationRequest(request.body().orElseThrow());
                case CURRENT_POLICY, COMMAND, RELEASE_DEPENDENCIES, RELEASE_EXECUTION_ELIGIBILITY -> { }
            }
        } catch (IllegalArgumentException invalid) {
            return rejected(400, Code.INVALID_REQUEST, request);
        }
        try {
            return switch (request.operation()) {
                case RELEASE_DEPENDENCIES -> new Response(200,
                        ManagementCodec
                            .dependencies(application.releaseDependencies(request.releaseRef().orElseThrow(),
                                    serviceState, currentAuthority))
                            .bytes());
                case RELEASE_EXECUTION_ELIGIBILITY -> new Response(200,
                        ManagementCodec.eligibility(application.releaseExecutionEligibility(
                                request.releaseRef().orElseThrow(), currentAuthority)).bytes());
                case REVOKE_RELEASE_EXECUTION -> new Response(200,
                        ManagementCodec.receipt(application.revokeReleaseExecution(principal.actor(),
                                request.key().orElseThrow(), revocation, currentAuthority)).bytes());
                case CURRENT_POLICY -> new Response(200,
                        ManagementCodec.policy(application.releaseAdmissionPolicy(currentAuthority)).bytes());
                case COMMAND -> application
                    .managementReceipt(principal.actor(), request.key().orElseThrow(), currentAuthority)
                    .map(receipt -> new Response(200, ManagementCodec.receipt(receipt).bytes()))
                    .orElseGet(() -> error(404, Code.NOT_OBSERVED, AdmissionKnowledge.NOT_OBSERVED, request));
                case REPLACE_POLICY -> new Response(200,
                        ManagementCodec
                            .receipt(application.replaceReleaseAdmissionPolicy(principal.actor(),
                                    request.key().orElseThrow(), update, currentAuthority))
                            .bytes());
            };
        } catch (PostgresReleaseAdmissionPolicies.Failure failure) {
            return switch (failure.code()) {
                case KEY_CONFLICT -> rejected(409, Code.KEY_INTENT_CONFLICT, request);
                case REVISION_CONFLICT -> rejected(409, Code.POLICY_REVISION_CONFLICT, request);
                case EXECUTION_REVISION_CONFLICT -> rejected(409, Code.EXECUTION_REVISION_CONFLICT, request);
                case RELEASE_ALREADY_REVOKED -> rejected(409, Code.RELEASE_ALREADY_REVOKED, request);
                case UNAVAILABLE -> rejected(503, Code.SERVICE_UNAVAILABLE, request);
                case INTEGRITY_FAILURE -> error(503, Code.INTEGRITY_FAILURE, AdmissionKnowledge.UNKNOWN, request);
            };
        } catch (SessionAuthorityException failure) {
            return switch (failure.reason()) {
                case UNAUTHORIZED -> forbidden(request);
                case RELEASE_UNAVAILABLE -> rejected(503, Code.RELEASE_UNAVAILABLE, request);
                case STORE_UNAVAILABLE -> error(503, Code.SERVICE_UNAVAILABLE, AdmissionKnowledge.UNKNOWN, request);
                case UNSUPPORTED -> rejected(503, Code.SERVICE_UNAVAILABLE, request);
                case OUTCOME_UNKNOWN -> error(503, Code.OUTCOME_UNKNOWN, AdmissionKnowledge.UNKNOWN, request);
                case INTEGRITY_FAILURE -> error(503, Code.INTEGRITY_FAILURE, AdmissionKnowledge.UNKNOWN, request);
                default -> error(503, Code.INTERNAL_ERROR, AdmissionKnowledge.UNKNOWN, request);
            };
        } catch (ManagedAgentService.LifecycleException unavailable) {
            return rejected(503, Code.SERVICE_UNAVAILABLE, request);
        } catch (DurableAgentProtocolException unavailable) {
            return error(503, Code.SERVICE_UNAVAILABLE, AdmissionKnowledge.UNKNOWN, request);
        } catch (RuntimeException unknown) {
            // A failure serializing or observing a committed value cannot prove non-admission.
            return error(503, Code.INTERNAL_ERROR, AdmissionKnowledge.UNKNOWN, request);
        }
    }

    private static Response rejected(int status, Code code, Request request) {
        return error(status, code, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, request);
    }

    private static Response error(int status, Code code, AdmissionKnowledge knowledge, Request request) {
        return new Response(status, ManagementCodec.error(new ManagementError(code, knowledge, request.key())).bytes());
    }
}
