package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Wraps only actual handler admission, preserving the original executable contract. */
final class SourceGuardedTools {
    private SourceGuardedTools() {}
    static Tool bind(Tool original,LocalSourcePermit permit) {
        var spec=original.spec();
        Tool.Builder builder=Tool.builder(spec.name()).description(spec.description())
                .inputContract(spec.inputContract()).schemaDialect(spec.outputSchemaDialect())
                .effect(original.effectKind()).timeout(original.timeout()).handler((invocation,context)->{
                    AdmissionDecision decision;
                    try {decision=Objects.requireNonNull(permit.admitTool(invocation,context),"source Tool admission");}
                    catch(RuntimeException failure){return CompletableFuture.completedFuture(ToolResult.terminalFailure(
                            "harness.source-authority-failed","Tool source authority could not establish current admission"));}
                    if(decision.outcome()==AdmissionDecision.Outcome.REJECT)return CompletableFuture.completedFuture(
                            ToolResult.terminalFailure(decision.reasonCode(),decision.explanation()));
                    return original.handler().execute(invocation,context);
                });
        spec.outputJsonSchema().ifPresent(builder::outputSchema);
        if(original.completesRun())builder.completesRun();
        Tool wrapped=builder.build();
        if(!wrapped.spec().equals(spec))throw new IllegalArgumentException("Source wrapper changed Tool declaration");
        return wrapped;
    }
}
