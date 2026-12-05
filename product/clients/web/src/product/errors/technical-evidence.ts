const MAX_TECHNICAL_EVIDENCE_CHARACTERS = 2_048;

/**
 * Keeps implementation diagnostics available without making them product copy.
 * The result is bounded and safe to place inside an explicitly disclosed code block.
 */
export function technicalFailureEvidence(failure: unknown): string {
  if (!(failure instanceof Error)) return "";
  const reasonCode = "reasonCode" in failure && typeof failure.reasonCode === "string"
    ? failure.reasonCode.trim()
    : "";
  const cause = failure.cause;
  const evidence = cause instanceof Error && cause.message.length > 0
    ? `${failure.message}: ${cause.message}`
    : failure.message;
  const combined = reasonCode.length > 0 ? `${reasonCode}: ${evidence}` : evidence;
  return boundedTechnicalEvidence(combined);
}

export function boundedTechnicalEvidence(value: string): string {
  return [...value]
    .slice(0, MAX_TECHNICAL_EVIDENCE_CHARACTERS)
    .join("")
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]/gu, "�");
}
