package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;

/** Trusted original publication and independently qualified runtime composition for business writes. @hidden */
public interface ManagedBusinessHost extends ManagedExecutionHost, ManagedMaterialHost {
    default io.github.ohyusu.longo.durable.session.EffectDisclosure readDisclosure() {
        return io.github.ohyusu.longo.durable.session.EffectDisclosure.DENY;
    }
    ScopeContext sourceScope();
    SecurityAuthority securityAuthority();
    ActorRef executor();
    RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
            EffectInvocation actualInvocation);
    RuntimeEvidence dispatchRuntime(PreparedBusinessOperation original, EffectInvocation actualInvocation);
}
