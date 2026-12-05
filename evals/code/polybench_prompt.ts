const WORKSPACE_CONSTRAINT = [
  "PolyBench evaluation constraint:",
  "modify production source only; do not modify tests, generated build output,",
  "VCS metadata, or files outside the workspace.",
].join(" ");

export function polybenchPrompt(task: string): string {
  return `${task.trimEnd()}\n\n${WORKSPACE_CONSTRAINT}`;
}
