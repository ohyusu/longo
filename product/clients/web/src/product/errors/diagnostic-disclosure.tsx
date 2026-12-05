import { DiagnosticCopyAction } from "./diagnostic-copy-action";
import { boundedTechnicalEvidence } from "./technical-evidence";

/** Ordinary product surfaces retain diagnostics without rendering them into the DOM. */
export function DiagnosticDisclosure({
  evidence,
  className,
}: {
  readonly evidence: string;
  readonly className?: string;
}) {
  const safeEvidence = boundedTechnicalEvidence(evidence);
  if (safeEvidence.length === 0) return null;
  return (
    <DiagnosticCopyAction
      evidence={safeEvidence}
      {...(className === undefined ? {} : { className })}
    />
  );
}
