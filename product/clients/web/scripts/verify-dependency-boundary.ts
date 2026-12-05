const forbidden = [
  "@base-ui/",
  "@tanstack/react-virtual",
  "lexical",
  "@lexical/",
  "streamdown",
  "@streamdown/",
  "shiki",
  "@pierre/diffs",
];

const glob = new Bun.Glob("src/product/**/*.{ts,tsx}");
const violations: string[] = [];
for await (const file of glob.scan({ cwd: import.meta.dir + "/.." })) {
  const source = await Bun.file(import.meta.dir + "/../" + file).text();
  for (const dependency of forbidden) {
    const pattern = new RegExp(`(?:from\\s+|import\\s*\\()(["'])${escape(dependency)}`);
    if (pattern.test(source)) violations.push(`${file}: ${dependency}`);
  }
}

if (violations.length > 0) {
  console.error("Product code bypasses a Longo foundation wrapper:\n" + violations.join("\n"));
  process.exit(1);
}

console.log("Dependency boundary verified: product/** imports no mechanical engine directly.");

function escape(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}
