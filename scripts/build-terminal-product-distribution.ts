import { createHash } from "node:crypto";
import { access, chmod, copyFile, lstat, mkdir, mkdtemp, readdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, dirname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnCommand } from "./windows-batch-command.ts";
import { assertSingleJavaDependencyVersion } from "./java-runtime-dependencies.ts";
import { collectNodeLicenseNotices } from "./node-license-notices.ts";
import { retainBunRuntimeNotices } from "./bun-runtime-notices.ts";
import {
  productBuildProfile,
  productExecutionManifest,
  productExecutionMode,
  productRuntimeCdsDirectory,
  productRuntimeModules,
  productRuntimeClasses,
  productSbomComponents,
  requireProductJavaVersion,
} from "./product-execution-mode.ts";

const REQUIRED_BUN = "1.3.14";
const REQUIRED_CLASSES = Object.freeze([
  "io/github/ohyusu/longo/producthost/LongoCodeProductHost.class",
  "io/github/ohyusu/longo/producthost/configuration/ProductConfigurationMain.class",
  "io/github/ohyusu/longo/producthost/provider/ProductModelHandle.class",
  "io/github/ohyusu/longo/producthost/provider/ProductProviderFactory.class",
  "io/github/ohyusu/longo/deepseek/DeepSeekChatCompletionsModel.class",
  "io/github/ohyusu/longo/product/provider/openai/OpenAiProductProviderFactory.class",
  "io/github/ohyusu/longo/product/provider/zhipu/ZhipuProductProviderFactory.class",
  "io/github/ohyusu/longo/producthost/session/ProductSessionStore.class",
  "io/github/ohyusu/longo/producthost/context/ToolLoopGuidanceProjector.class",
  "io/github/ohyusu/longo/producthost/context/ToolResultCompactionProjector.class",
  "io/github/ohyusu/longo/producthost/terminal/ProductInteractiveTerminalService.class",
  "io/github/ohyusu/longo/producthost/workspace/ProductManagedWorktreeService.class",
  "io/github/ohyusu/longo/appserver/LongoAppServerMain.class",
  "io/github/ohyusu/longo/web/LongoWebMain.class",
  "io/github/ohyusu/longo/core/AgentRunners.class",
  "io/github/ohyusu/longo/session/file/FileSessionStore.class",
  "io/github/ohyusu/longo/session/codec/SessionEntryCodec.class",
  "com/pty4j/PtyProcess.class",
  "resources/com/pty4j/native/darwin/libpty.dylib",
  "resources/com/pty4j/native/darwin/pty4j-unix-spawn-helper",
  "resources/com/pty4j/native/linux/x86-64/libpty.so",
  "resources/com/pty4j/native/linux/aarch64/libpty.so",
  "resources/com/pty4j/native/win/x86-64/conpty.dll",
  "resources/com/pty4j/native/win/aarch64/conpty.dll",
]);
const REJECTED_CLASSES = Object.freeze([
  "com/anthropic/client/AnthropicClient.class",
  "io/opentelemetry/api/GlobalOpenTelemetry.class",
  "io/opentelemetry/sdk/OpenTelemetrySdk.class",
  "io/opentelemetry/exporter/otlp/http/trace/OtlpHttpSpanExporter.class",
]);
const FORBIDDEN_LIBRARY = /(?:testkit|opentelemetry|otel.*exporter|sentry|datadog|newrelic)/iu;
const REQUIRED_SBOM_COMPONENTS = Object.freeze([
  "longo-web",
  "longo-product-host",
  "longo-deepseek",
  "longo-product-provider-openai",
  "longo-product-provider-zhipu",
  "longo-session-codec",
]);
const FORBIDDEN_SBOM_COMPONENT = /anthropic/iu;
// Resolve once at the product consumer. Independently resolved Provider graphs
// must never be concatenated into a flat JVM classpath.
const RUNTIME_MODULES = Object.freeze([":longo-web"]);
const executionMode = productExecutionMode(process.env.LONGO_EXECUTION_MODE);
const PRODUCT_PROFILE = productBuildProfile(executionMode);
const projectRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");

if (process.argv.length < 3 || process.argv.length > 4
  || (process.argv[3] !== undefined && process.argv[3] !== "--host-only")) {
  throw new Error(
    "Usage: bun scripts/build-terminal-product-distribution.ts <new-output-directory> [--host-only]",
  );
}
if (Bun.version !== REQUIRED_BUN) throw new Error(`Bun ${REQUIRED_BUN} is required; received ${Bun.version}`);
const requestedOutput = process.argv[2];
if (requestedOutput === undefined || requestedOutput.trim().length === 0) {
  throw new Error("Distribution output path is required");
}
const destination = resolve(requestedOutput);
const hostOnly = process.argv[3] === "--host-only";
if (await exists(destination, false)) throw new Error(`Distribution output already exists; refusing to overwrite: ${destination}`);

const javaHome = process.env.JAVA_HOME?.trim();
if (javaHome === undefined || javaHome.length === 0) {
  throw new Error("JAVA_HOME must select a distribution containing jlink (managed requires JDK 21 or later; other modes require JDK 17)");
}
const executableSuffix = process.platform === "win32" ? ".exe" : "";
const java = join(javaHome, "bin", `java${executableSuffix}`);
const jar = join(javaHome, "bin", `jar${executableSuffix}`);
const jlink = join(javaHome, "bin", `jlink${executableSuffix}`);
for (const executable of [java, jar, jlink]) await access(executable);
requireProductJavaVersion(executionMode, await capture(java, ["-version"], projectRoot, true));
const maven = mavenExecutable();
const projectVersion = (await capture(maven,
  ["-q", "-DforceStdout", "-Dstyle.color=never", "org.apache.maven.plugins:maven-help-plugin:evaluate", "-Dexpression=project.version"],
  projectRoot)).trim();
if (!/^[A-Za-z0-9][A-Za-z0-9._+-]*$/u.test(projectVersion)) {
  throw new Error(`Maven returned an invalid project version: ${projectVersion}`);
}

const buildRoot = await mkdtemp(join(tmpdir(), "longo-product-distribution-build."));
let stagingRoot: string | undefined;
try {
  const libraries = join(buildRoot, "runtime-lib");
  await mkdir(libraries, { recursive: true });
  // Release assembly must not inherit removed hashed Renderer assets or stale
  // Java classes from an earlier incremental build. The selected runtime
  // reactor is small enough to rebuild cleanly, and the package must be an
  // exact projection of the current source tree.
  await run(maven, ["-q", PRODUCT_PROFILE, "-pl", RUNTIME_MODULES.join(","), "-am",
    "-DskipTests", "clean", "install"], projectRoot);
  const bomPaths: string[] = [];
  for (const module of RUNTIME_MODULES) {
    await run(maven, ["-q", PRODUCT_PROFILE, "-pl", module, "-Dmaven.deploy.skip=false",
      "org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom", "-DoutputFormat=json",
      "-DoutputName=longo-product-runtime-bom", "-DschemaVersion=1.6",
      "-DincludeTestScope=false", "-DincludeBomSerialNumber=false"], projectRoot);
    bomPaths.push(join(projectRoot, modulePath(module), "target/longo-product-runtime-bom.json"));
  }
  const sbom = join(buildRoot, "longo-product-runtime-bom.json");
  await mergeJavaSboms(bomPaths, sbom);
  await verifyJavaSbom(sbom);
  for (const module of RUNTIME_MODULES) {
    await run(maven, ["-q", PRODUCT_PROFILE, "-pl", module,
      "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies", "-DincludeScope=runtime",
      `-DoutputDirectory=${libraries}`], projectRoot);
  }

  await mkdir(dirname(destination), { recursive: true });
  stagingRoot = await mkdtemp(join(dirname(destination), ".longo-distribution-stage-"));
  const output = join(stagingRoot, "bundle");
  await mkdir(output);
  await mkdir(join(output, "runtime/bin"), { recursive: true });
  await mkdir(join(output, "runtime/lib"), { recursive: true });
  const launchers: string[] = [];
  if (!hostOnly) {
    const terminalRoot = join(projectRoot, "product/clients/terminal");
    await run(process.execPath, ["run", "prepare:client"], terminalRoot);
    await run(process.execPath, ["run", "check"], terminalRoot);
    await run(process.execPath, ["run", "build:standalone"], terminalRoot);
    const compiled = await firstExisting([join(terminalRoot, `dist/longo${executableSuffix}`),
      join(terminalRoot, "dist/longo")]);
    const launcher = join(output, `longo${executableSuffix}`);
    await copyFile(compiled, launcher);
    launchers.push(launcher);
    await collectNodeLicenseNotices({ packageRoot: terminalRoot,
      outputDirectory: join(output, "node-licenses"), label: "Longo Terminal dependency notices" });
    await retainBunRuntimeNotices(join(output, "bun-runtime-licenses"));
  }
  for (const name of ["longo-app-server", "longo-web"]) {
    const sourceLauncher = join(projectRoot, "packaging/runtime/bin", name);
    const launcherBody = await readFile(sourceLauncher, "utf8");
    if (!launcherBody.includes("LONGO_AVAILABLE_PROVIDERS=deepseek,openai,openai-compatible,zhipu\n")
      || /LONGO_AVAILABLE_PROVIDERS=.*anthropic/u.test(launcherBody)) {
      throw new Error(`${name} does not declare the exact bundled Provider manifest`);
    }
    await copyFile(sourceLauncher, join(output, "runtime/bin", name));
  }
  for (const name of ["LICENSE", "NOTICE"]) await copyFile(join(projectRoot, name), join(output, name));
  await copyFile(join(projectRoot, "packaging/runtime/bin/longo-host-mode"),
    join(output, "runtime/bin/longo-host-mode"));
  await writeFile(join(output, "EXECUTION_MODES"), productExecutionManifest(executionMode), "utf8");
  await copyFile(sbom, join(output, "JAVA-SBOM.cdx.json"));
  await writeFile(join(output, "VERSION"), `${projectVersion}\n`, "utf8");
  for (const dependency of await regularFiles(libraries)) {
    await copyFile(dependency, join(output, "runtime/lib", basename(dependency)));
  }
  // copy-dependencies already supplies the Host and Provider packs. Only the
  // consumer's own jar is absent from its resolved runtime dependencies.
  const webJar = `longo-web-${projectVersion}.jar`;
  await copyFile(join(projectRoot, "product/longo-web/target", webJar),
    join(output, "runtime/lib", webJar));

  await verifyRuntimeLibraries(join(output, "runtime/lib"), jar);
  await verifyProductHostService(join(output, "runtime/lib"), jar, projectVersion);
  await run(jlink, ["--add-modules",
    productRuntimeModules(executionMode),
    "--strip-debug", "--no-header-files", "--no-man-pages", "--compress=2", "--generate-cds-archive",
    "--output", join(output, "runtime/jre")], projectRoot);
  // Every shipped launcher bounds the heap at 4 GiB, so HotSpot always uses
  // compressed object pointers on the supported x64/arm64 targets. Retain the
  // archive it actually maps and do not ship the unreachable no-oops variant.
  const cdsRoot = join(output, "runtime/jre", productRuntimeCdsDirectory(process.platform));
  await access(join(cdsRoot, "classes.jsa"));
  await rm(join(cdsRoot, "classes_nocoops.jsa"), { force: true });
  if (process.platform !== "win32") {
    for (const executable of [...launchers, join(output, "runtime/jre/bin/java"),
      join(output, "runtime/bin/longo-app-server"), join(output, "runtime/bin/longo-web")]) {
      await chmod(executable, 0o755);
    }
  }
  await writeChecksums(output);
  // A caller may claim the destination after preflight. Publish the completed
  // bundle once without replacement and clean only directories owned by this build.
  const python = process.platform === "win32" ? "python" : "python3";
  await run(python, [join(projectRoot, "scripts/publish-new-directory.py"), output, destination], projectRoot);
  process.stdout.write(`Unsigned multi-Provider product bundle assembled at ${destination}\n`);
} finally {
  try {
    if (stagingRoot !== undefined) await rm(stagingRoot, { recursive: true, force: true });
  } finally {
    await rm(buildRoot, { recursive: true, force: true });
  }
}

async function verifyRuntimeLibraries(root: string, jarExecutable: string): Promise<void> {
  const jars = (await regularFiles(root)).filter((path) => path.endsWith(".jar"));
  if (jars.length === 0) throw new Error("Product distribution contains no Runtime libraries");
  const classes = new Set<string>();
  for (const library of jars) {
    if (FORBIDDEN_LIBRARY.test(basename(library))) {
      throw new Error(`Product distribution must not contain optional/test/telemetry library: ${basename(library)}`);
    }
    for (const entry of (await capture(jarExecutable, ["tf", library])).split(/\r?\n/u)) {
      if (entry.length > 0) classes.add(entry);
    }
  }
  for (const required of [...REQUIRED_CLASSES, ...productRuntimeClasses(executionMode)]) {
    if (!classes.has(required)) throw new Error(`Product distribution is missing required class: ${required}`);
  }
  for (const rejected of REJECTED_CLASSES) {
    if (classes.has(rejected)) throw new Error(`Product distribution must not contain: ${rejected}`);
  }
}

async function verifyProductHostService(root: string, jarExecutable: string, version: string): Promise<void> {
  const host = join(root, `longo-product-host-${version}.jar`);
  const service = "META-INF/services/io.github.ohyusu.longo.appserver.task.CodeProductHost";
  const temporary = join(buildRoot, "service-check");
  await mkdir(temporary, { recursive: true });
  await run(jarExecutable, ["xf", host, service], temporary);
  const body = await readFile(join(temporary, service), "utf8");
  if (body.trim() !== "io.github.ohyusu.longo.producthost.LongoCodeProductHost") {
    throw new Error("Product distribution is missing its exact CodeProductHost service");
  }
}

function modulePath(module: string): string {
  const name = module.replace(/^:/u, "");
  return name.startsWith("longo-product-provider-")
    ? `product/provider-packs/${name}`
    : `product/${name}`;
}

async function mergeJavaSboms(paths: readonly string[], outputPath: string): Promise<void> {
  const documents = await Promise.all(paths.map(async (path) => JSON.parse(await readFile(path, "utf8")) as {
    bomFormat: string;
    specVersion: string;
    version?: number;
    metadata: { component: Record<string, unknown> };
    components?: Array<Record<string, unknown>>;
    dependencies?: Array<{ ref: string; dependsOn?: string[] }>;
  }));
  const primary = documents[0];
  if (primary === undefined) throw new Error("At least one Java SBOM is required");
  assertSingleJavaDependencyVersion(documents.flatMap(
    (document) => [document.metadata.component, ...(document.components ?? [])],
  ));
  const components = new Map<string, Record<string, unknown>>();
  const dependencies = new Map<string, Set<string>>();
  const identity = (component: Record<string, unknown>) => String(component["bom-ref"]
    ?? `${String(component.group ?? "")}:${String(component.name ?? "")}:${String(component.version ?? "")}`);
  for (const [index, document] of documents.entries()) {
    if (document.bomFormat !== "CycloneDX" || document.specVersion !== "1.6") {
      throw new Error("Provider SBOM is not CycloneDX 1.6");
    }
    if (index > 0) components.set(identity(document.metadata.component), document.metadata.component);
    for (const component of document.components ?? []) components.set(identity(component), component);
    for (const dependency of document.dependencies ?? []) {
      const targets = dependencies.get(dependency.ref) ?? new Set<string>();
      for (const target of dependency.dependsOn ?? []) targets.add(target);
      dependencies.set(dependency.ref, targets);
    }
  }
  await writeFile(outputPath, `${JSON.stringify({
    bomFormat: primary.bomFormat,
    specVersion: primary.specVersion,
    version: primary.version ?? 1,
    metadata: primary.metadata,
    components: [...components.values()],
    dependencies: [...dependencies].map(([ref, dependsOn]) => ({ ref, dependsOn: [...dependsOn] })),
  }, null, 2)}\n`, "utf8");
}

async function verifyJavaSbom(path: string): Promise<void> {
  const document = JSON.parse(await readFile(path, "utf8")) as {
    bomFormat?: unknown;
    specVersion?: unknown;
    metadata?: { component?: { name?: unknown } };
    components?: Array<{
      group?: unknown;
      name?: unknown;
      version?: unknown;
      licenses?: Array<{ license?: { id?: unknown; name?: unknown }; expression?: unknown }>;
    }>;
  };
  if (document.bomFormat !== "CycloneDX" || document.specVersion !== "1.6"
    || document.metadata?.component?.name !== "longo-web"
    || !Array.isArray(document.components)) {
    throw new Error("Product Java SBOM is not the expected longo-web CycloneDX 1.6 document");
  }
  const names = new Set<string>([document.metadata.component.name]);
  const policy = JSON.parse(await readFile(join(projectRoot, "scripts/sbom-license-policy.json"), "utf8")) as {
    allowed?: unknown;
  };
  if (!Array.isArray(policy.allowed) || !policy.allowed.every((entry) => typeof entry === "string")) {
    throw new Error("Product Java SBOM license policy is invalid");
  }
  const allowedLicenses = new Set(policy.allowed as string[]);
  for (const component of document.components) {
    if (typeof component.name !== "string" || typeof component.version !== "string") {
      throw new Error("Product Java SBOM contains an unidentified component");
    }
    names.add(component.name);
    if (FORBIDDEN_SBOM_COMPONENT.test(component.name)) {
      throw new Error(`Product Java SBOM contains an optional provider component: ${component.name}`);
    }
    if (!Array.isArray(component.licenses) || component.licenses.length === 0) {
      throw new Error(`Product Java SBOM component has no declared license: ${component.name}`);
    }
    for (const entry of component.licenses) {
      const license = entry.license?.id ?? entry.license?.name ?? entry.expression;
      if (typeof license !== "string" || !allowedLicenses.has(license)) {
        throw new Error(`Product Java SBOM contains an unreviewed license for ${component.name}: ${String(license)}`);
      }
    }
  }
  for (const required of [...REQUIRED_SBOM_COMPONENTS, ...productSbomComponents(executionMode)]) {
    if (!names.has(required)) throw new Error(`Product Java SBOM is missing required component: ${required}`);
  }
}

async function writeChecksums(root: string): Promise<void> {
  const files = (await regularFiles(root)).filter((path) => path !== join(root, "SHA256SUMS"))
    .sort((left, right) => portable(relative(root, left)).localeCompare(portable(relative(root, right)), "en"));
  const lines: string[] = [];
  for (const file of files) {
    const digest = createHash("sha256").update(await readFile(file)).digest("hex");
    lines.push(`${digest}  ./${portable(relative(root, file))}`);
  }
  await writeFile(join(root, "SHA256SUMS"), `${lines.join("\n")}\n`, "utf8");
}

async function regularFiles(root: string): Promise<string[]> {
  const files: string[] = [];
  const pending = [root];
  while (pending.length > 0) {
    const directory = pending.pop()!;
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const path = join(directory, entry.name);
      if (entry.isDirectory()) pending.push(path);
      else if (entry.isFile()) files.push(path);
    }
  }
  return files;
}

async function firstExisting(candidates: readonly string[]): Promise<string> {
  for (const candidate of candidates) if (await exists(candidate)) return candidate;
  throw new Error(`Compiled Terminal executable is missing: ${candidates.join(", ")}`);
}

async function exists(path: string, followSymlinks = true): Promise<boolean> {
  try {
    await (followSymlinks ? stat(path) : lstat(path));
    return true;
  } catch (failure) {
    if (isNodeError(failure) && failure.code === "ENOENT") return false;
    throw failure;
  }
}

async function run(executable: string, arguments_: readonly string[], cwd: string): Promise<void> {
  const command = spawnCommand(executable, arguments_);
  const child = Bun.spawn([...command.argv], { cwd, env: process.env, stdin: "inherit", stdout: "inherit",
    stderr: "inherit", ...(command.windowsVerbatimArguments === undefined ? {} : { windowsVerbatimArguments: command.windowsVerbatimArguments }) });
  const exitCode = await child.exited;
  if (exitCode !== 0) throw new Error(`${executable} failed with exit code ${String(exitCode)}`);
}

async function capture(executable: string, arguments_: readonly string[], cwd = projectRoot,
  includeStderr = false): Promise<string> {
  const command = spawnCommand(executable, arguments_);
  const child = Bun.spawn([...command.argv], { cwd, env: process.env, stdin: "ignore", stdout: "pipe",
    stderr: "pipe", ...(command.windowsVerbatimArguments === undefined ? {} : { windowsVerbatimArguments: command.windowsVerbatimArguments }) });
  const [stdout, stderr, exitCode] = await Promise.all([new Response(child.stdout).text(),
    new Response(child.stderr).text(), child.exited]);
  if (exitCode !== 0) {
    const details = [stdout.trim(), stderr.trim()].filter(Boolean).join("\n");
    throw new Error(`${executable} failed with exit code ${String(exitCode)}${details ? "\n" + details : ""}`);
  }
  return includeStderr ? `${stdout}${stderr}` : stdout;
}

function mavenExecutable(): string {
  return join(projectRoot, process.platform === "win32" ? "mvnw.cmd" : "mvnw");
}

function portable(value: string): string {
  return sep === "/" ? value : value.split(sep).join("/");
}

function isNodeError(value: unknown): value is NodeJS.ErrnoException {
  return value instanceof Error && "code" in value;
}
