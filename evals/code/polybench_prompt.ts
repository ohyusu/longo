const WORKSPACE_CONSTRAINT = [
  "PolyBench evaluation constraint:",
  "modify production source only (Java files under src/main/java in any module); do not modify tests, generated build output,",
  "VCS metadata, or files outside the workspace.",
].join(" ");

export function polybenchPrompt(task: string): string {
  return `${task.trimEnd()}\n\n${WORKSPACE_CONSTRAINT}`;
}
