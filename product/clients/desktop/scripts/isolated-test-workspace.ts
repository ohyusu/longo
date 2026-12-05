import { cp, mkdtemp, realpath, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, isAbsolute, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const packageDirectory = resolve(dirname(fileURLToPath(import.meta.url)), "..");
export const sourceRepository = resolve(packageDirectory, "../../..");
const template = resolve(sourceRepository, "testing/fixtures/coding-agent-sandbox");

export interface IsolatedTestWorkspace {
  readonly root: string;
  readonly workspace: string;
  readonly dispose: () => Promise<void>;
}

export async function createIsolatedTestWorkspace(label: string): Promise<IsolatedTestWorkspace> {
  if (!/^[a-z0-9-]{1,48}$/u.test(label)) throw new Error("Test workspace label is invalid");
  const root = await mkdtemp(join(tmpdir(), `longo-code-${label}.`));
  const workspace = join(root, "coding-agent-sandbox");
  await cp(template, workspace, { recursive: true, errorOnExist: true });
  await assertOutsideSourceRepository(workspace);
  return Object.freeze({
    root,
    workspace,
    dispose: async () => rm(root, { recursive: true, force: true }),
  });
}

export async function assertOutsideSourceRepository(workspace: string): Promise<void> {
  if (!isAbsolute(workspace)) throw new Error("Test workspace must be absolute");
  const [canonicalWorkspace, canonicalRepository] = await Promise.all([
    realpath(workspace),
    realpath(sourceRepository),
  ]);
  const fromRepository = relative(canonicalRepository, canonicalWorkspace);
  const outside = fromRepository === ".."
    || fromRepository.startsWith(`..${sep}`)
    || isAbsolute(fromRepository);
  if (!outside) {
    throw new Error("Product tests must never use the Longo source repository as a workspace");
  }
}
