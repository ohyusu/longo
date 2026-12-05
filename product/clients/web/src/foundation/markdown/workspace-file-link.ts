export interface WorkspaceFileLink {
  readonly path: string;
  readonly startLine: number;
}

// Parsing produces an intent, never a filesystem permission or a reference ID.
export function parseWorkspaceFileLink(href: string | undefined): WorkspaceFileLink | null {
  if (!href || href.length > 4096 || /[\u0000-\u001f\u007f]/u.test(href)
    || /^(?:javascript|data|file|https?|mailto|vbscript):/iu.test(href)) return null;
  let path = href;
  let startLine = 1;
  const location = /(?::([0-9]+)(?::[0-9]+)?(?:-[0-9]+(?::[0-9]+)?)?|#L([0-9]+)(?:C[0-9]+)?(?:-L?[0-9]+(?:C[0-9]+)?)?)$/u.exec(path);
  if (location) {
    startLine = Number(location[1] ?? location[2]);
    if (!Number.isInteger(startLine) || startLine < 1 || startLine > 2_147_483_647) return null;
    path = path.slice(0, location.index);
  }
  if (/[?#]/u.test(path)) return null;
  try {
    path = decodeURIComponent(path);
  } catch {
    return null;
  }
  if (!path.trim() || /[\u0000-\u001f\u007f]/u.test(path)
    || path.startsWith("//") || path.startsWith("\\\\") || path.startsWith("~")
    || (/^[a-z][a-z0-9+.-]*:/iu.test(path) && !/^[a-z]:[/\\]/iu.test(path))) return null;
  if (path.replaceAll("\\", "/").split("/").includes("..")) return null;
  return { path, startLine };
}
