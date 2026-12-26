package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.core.interpreter.GuardedToolHandler;
import java.util.Objects;

/** Wraps only actual handler admission, preserving the original executable contract. */
final class SourceGuardedTools {
    private SourceGuardedTools() {}
    static Tool bind(Tool original,LocalSourcePermit permit) {
        var spec=original.spec();
        Tool.Builder builder=Tool.builder(spec.name()).description(spec.description())
                .inputContract(spec.inputContract()).schemaDialect(spec.outputSchemaDialect())
                .effect(original.effectKind()).timeout(original.timeout())
                .handler(new GuardedToolHandler(original.handler(), (invocation, context) -> {
                    try {
                        return Objects.requireNonNull(permit.admitTool(invocation, context), "source Tool admission");
                    } catch (RuntimeException failure) {
                        return AdmissionDecision.reject("harness.source-authority-failed",
                                "Tool source authority could not establish current admission");
                    }
                }));
        spec.outputJsonSchema().ifPresent(builder::outputSchema);
        if(original.completesRun())builder.completesRun();
        Tool wrapped=builder.build();
        if(!wrapped.spec().equals(spec))throw new IllegalArgumentException("Source wrapper changed Tool declaration");
        return wrapped;
    }
}
