import { readdir, readFile, stat } from "node:fs/promises";
import { join, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { gzipSync } from "node:zlib";

const dist = new URL("../dist/", import.meta.url);
const assets = new URL("./assets/", dist);
const javaResources = new URL(
  "../../../longo-web/src/main/resources/web/",
  import.meta.url,
);

interface Budget {
  readonly label: string;
  readonly file: URL;
  readonly maxBytes: number;
  readonly maxGzipBytes?: number;
}

const assetNames = await readdir(assets);
const exactChunk = (prefix: string): URL => {
  const matches = assetNames.filter((name) =>
    name.startsWith(`${prefix}-`) && name.endsWith(".js")
  );
  if (matches.length !== 1) {
    throw new Error(
      `Expected one ${prefix} production chunk, found ${matches.length}`,
    );
  }
  return new URL(`./assets/${matches[0]}`, dist);
};

const workerNames = assetNames.filter((name) =>
  name.startsWith("worker-") && name.endsWith(".js")
);
if (workerNames.length !== 1) {
  throw new Error(`Expected one Diff Worker chunk, found ${workerNames.length}`);
}

const budgets: readonly Budget[] = [
  {
    label: "initial bootstrap",
    file: new URL("./bootstrap.js", dist),
    maxBytes: 560_000,
    maxGzipBytes: 165_000,
  },
  {
    label: "Review workbench surface",
    file: exactChunk("review-panel"),
    maxBytes: 72_000,
    maxGzipBytes: 20_000,
  },
  {
    label: "deferred model-usage evidence",
    file: exactChunk("usage-evidence-card"),
    maxBytes: 14_000,
    maxGzipBytes: 4_500,
  },
  {
    label: "Settings surface",
    file: exactChunk("settings-dialog"),
    maxBytes: 36_000,
    maxGzipBytes: 10_000,
  },
  {
    label: "Settings reusable-access surface",
    file: exactChunk("settings-access-section"),
    maxBytes: 6_000,
    maxGzipBytes: 2_500,
  },
  {
    label: "Settings update surface",
    file: exactChunk("settings-update-section"),
    maxBytes: 6_000,
    maxGzipBytes: 2_500,
  },
  {
    label: "active Chinese product locale",
    file: exactChunk("product-i18n"),
    // The locale is an eager product contract, so keep its transfer budget
    // tight while allowing bounded growth from user-facing state coverage.
    maxBytes: 104_000,
    maxGzipBytes: 30_000,
  },
  {
    label: "deferred English product locale",
    file: exactChunk("product-messages-en"),
    maxBytes: 104_000,
    maxGzipBytes: 27_000,
  },
  {
    label: "Lexical Composer",
    file: exactChunk("prompt-editor"),
    maxBytes: 260_000,
    maxGzipBytes: 80_000,
  },
  {
    label: "streaming Markdown renderer",
    file: exactChunk("markdown-renderer"),
    maxBytes: 64_000,
    maxGzipBytes: 24_000,
  },
  {
    label: "Pierre Diff renderer",
    file: exactChunk("pierre-diff-renderer"),
    maxBytes: 330_000,
    maxGzipBytes: 86_000,
  },
  {
    label: "Pierre Diff Worker",
    file: new URL(`./assets/${workerNames[0]}`, dist),
    maxBytes: 900_000,
  },
  {
    label: "application CSS",
    file: new URL("./app.css", dist),
    // Tailwind's raw selector names make the uncompressed ceiling a useful
    // regression alarm, not a transfer-size proxy. The refined two-theme
    // workbench stays under a tighter 16 KB gzip budget while allowing the
    // source-owned task navigation and responsive review states enough raw
    // headroom. Raw size remains a structural alarm; gzip is the delivery
    // cost users actually pay.
    // Source-owned settings states add selectors but gzip remains the user
    // transfer boundary. Keep a small bounded raw headroom after the
    // Appearance section was split from the Settings feature chunk.
    maxBytes: 90_000,
    maxGzipBytes: 16_000,
  },
];

const measured: string[] = [];
for (const budget of budgets) {
  const bytes = (await stat(budget.file)).size;
  if (bytes > budget.maxBytes) {
    throw new Error(
      `${budget.label} is ${bytes} bytes; budget is ${budget.maxBytes}`,
    );
  }
  let summary = `${budget.label} ${bytes} B`;
  if (budget.maxGzipBytes !== undefined) {
    const gzipBytes = gzipSync(await readFile(budget.file)).byteLength;
    if (gzipBytes > budget.maxGzipBytes) {
      throw new Error(
        `${budget.label} gzip is ${gzipBytes} bytes; budget is ${budget.maxGzipBytes}`,
      );
    }
    summary += ` / gzip ${gzipBytes} B`;
  }
  measured.push(summary);
}

// The entry file alone is not the initial JavaScript cost: Vite emits shared
// static dependencies as modulepreload links. Keep one aggregate first-paint
// budget so moving code between eager chunks cannot create a false win.
const indexHtml = await readFile(new URL("./index.html", dist), "utf8");
const initialScriptNames = [
  "bootstrap.js",
  ...Array.from(indexHtml.matchAll(/rel="modulepreload"[^>]*href="\/([^"]+)"/gu))
    .map((match) => match[1])
    .filter((name): name is string => name !== undefined),
];
// Composer selection labels are eager, but an unopened selector must not pull
// the Select/positioning engine back into startup. Count shared chunks too.
if (initialScriptNames.some((name) => name.startsWith("assets/select-menu-"))) {
  throw new Error("Composer Select menu must load on interaction, not during startup");
}
if (initialScriptNames.some((name) => name.startsWith("assets/product-messages-en-"))) {
  throw new Error("The English product catalog must load by locale, not during Chinese startup");
}
if (initialScriptNames.length > 20) {
  throw new Error(
    `initial eager JavaScript requires ${initialScriptNames.length} requests; budget is 20`,
  );
}
const initialScripts = await Promise.all(initialScriptNames.map((name) =>
  readFile(new URL(name, dist))
));
const initialBytes = initialScripts.reduce((total, content) => total + content.byteLength, 0);
const initialGzipBytes = initialScripts.reduce(
  (total, content) => total + gzipSync(content).byteLength,
  0,
);
if (initialBytes > 860_000 || initialGzipBytes > 245_000) {
  throw new Error(
    `initial eager JavaScript is ${initialBytes} bytes / gzip ${initialGzipBytes} bytes; `
      + "budget is 860000 / gzip 245000",
  );
}
measured.push(
  `initial eager JavaScript ${initialBytes} B / gzip ${initialGzipBytes} B / ${initialScriptNames.length} requests`,
);

const regularFiles = async (root: URL): Promise<readonly string[]> => {
  const entries = await readdir(root, { recursive: true });
  const facts = await Promise.all(entries.map(async (name) => ({
    name,
    regular: (await stat(join(fileURLToPath(root), name))).isFile(),
  })));
  return facts.filter((fact) => fact.regular).map((fact) => fact.name).sort();
};
const distFiles = await regularFiles(dist);
const resourceFiles = await regularFiles(javaResources);
// Legal materials are shipped alongside the renderer but are never imported by it.
// Keep the renderer budget unchanged and verify the complete mirror below.
const licenseFiles = distFiles.filter((name) => name.startsWith(`node-licenses${sep}`));
const rendererFiles = distFiles.filter((name) => !name.startsWith(`node-licenses${sep}`));
if (!licenseFiles.includes(join("node-licenses", "NOTICE.txt"))
    || !licenseFiles.includes(join("node-licenses", "inventory.json"))) {
  throw new Error("Production bundle is missing third-party license notices");
}
// Pierre and Markdown both render from a deliberate offline language catalog.
// Importing Shiki's catch-all registries expands this to 400+ resources and
// roughly doubles the bundled Web payload without improving first-run UX.
const maxBundleFiles = 165;
const maxBundleBytes = 8 * 1024 * 1024;
if (rendererFiles.length > maxBundleFiles) {
  throw new Error(
    `production renderer contains ${rendererFiles.length} files; budget is ${maxBundleFiles}`,
  );
}
const bundleBytes = (await Promise.all(
  rendererFiles.map(async (name) => (await stat(join(fileURLToPath(dist), name))).size),
)).reduce((total, bytes) => total + bytes, 0);
if (bundleBytes > maxBundleBytes) {
  throw new Error(
    `production renderer is ${bundleBytes} bytes; budget is ${maxBundleBytes}`,
  );
}
measured.push(`production renderer ${bundleBytes} B / ${rendererFiles.length} files`);
const licenseBytes = (await Promise.all(
  licenseFiles.map(async (name) => (await stat(join(fileURLToPath(dist), name))).size),
)).reduce((total, bytes) => total + bytes, 0);
measured.push(`third-party license materials ${licenseBytes} B / ${licenseFiles.length} files`);
if (JSON.stringify(resourceFiles) !== JSON.stringify(distFiles)) {
  throw new Error("Java Web resources are not an exact production bundle mirror");
}
for (const name of distFiles) {
  const [built, bundled] = await Promise.all([
    readFile(join(fileURLToPath(dist), name)),
    readFile(join(fileURLToPath(javaResources), name)),
  ]);
  if (!built.equals(bundled)) {
    throw new Error(`Java Web resource is stale or misrouted: ${name}`);
  }
}

console.log(
  `Bundle budgets and Java resource mirror verified:\n${measured.join("\n")}`,
);
