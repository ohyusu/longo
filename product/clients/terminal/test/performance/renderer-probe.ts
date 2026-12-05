import { performance } from "node:perf_hooks";
if (Bun.version !== "1.3.14") {
  throw new Error("Renderer budget requires Bun 1.3.14");
}

const WIDTH = 120;
const HEIGHT = 40;
const TRANSCRIPT_LINES = 100_000;
const DIFF_LINES = 5_000;
const STREAM_UPDATES = 400;
const STEADY_FRAMES = 300;

interface LatencySummary {
  readonly samples: number;
  readonly p50Ms: number;
  readonly p95Ms: number;
  readonly maxMs: number;
}

interface RendererEvidence {
  readonly moduleLoadMs: number;
  readonly startupMs: number;
  readonly coldRendererReadyMs: number;
  readonly rssIdleBytes: number;
  readonly idleCpuPercent: number;
  readonly transcriptInitialMs: number;
  readonly transcriptSteady: LatencySummary;
  readonly diffInitialMs: number;
  readonly markdownStreaming: LatencySummary;
  readonly resize: LatencySummary;
  readonly rssPeakBytes: number;
}

async function measureIdleCpu(milliseconds: number): Promise<number> {
  const cpuStart = process.cpuUsage();
  const wallStart = performance.now();
  await Bun.sleep(milliseconds);
  const cpu = process.cpuUsage(cpuStart);
  const wallMicros = (performance.now() - wallStart) * 1_000;
  return ((cpu.user + cpu.system) / wallMicros) * 100;
}

async function timedAsync<T>(operation: () => Promise<T>): Promise<{ readonly value: T; readonly elapsedMs: number }> {
  const start = performance.now();
  const value = await operation();
  return { value, elapsedMs: performance.now() - start };
}

function quantiles(samples: readonly number[]): LatencySummary {
  const ordered = [...samples].sort((left, right) => left - right);
  const percentile = (ratio: number): number => {
    const index = Math.min(ordered.length - 1, Math.max(0, Math.ceil(ordered.length * ratio) - 1));
    return ordered[index] ?? 0;
  };
  return {
    samples: ordered.length,
    p50Ms: percentile(0.5),
    p95Ms: percentile(0.95),
    maxMs: ordered.at(-1) ?? 0,
  };
}

function transcript(): string {
  const rows = new Array<string>(TRANSCRIPT_LINES);
  for (let index = 0; index < TRANSCRIPT_LINES; index++) {
    rows[index] = `${index.toString().padStart(6, "0")} ${index % 3 === 0 ? "assistant" : "tool"} Longo Agent streaming evidence 中文 😀`;
  }
  return rows.join("\n");
}

function unifiedDiff(): string {
  const rows = ["--- a/src/Agent.java", "+++ b/src/Agent.java", `@@ -1,${DIFF_LINES} +1,${DIFF_LINES} @@`];
  for (let index = 0; index < DIFF_LINES; index++) {
    const prefix = index % 5 === 0 ? "+" : index % 7 === 0 ? "-" : " ";
    rows.push(`${prefix}line ${index}: return \"Longo Agent 中文 ${index}\";`);
  }
  return rows.join("\n");
}

function markdownAt(update: number): string {
  return [
    "# Longo Agent task",
    "",
    "Streaming **Markdown** with 中文, links, lists and a fenced block.",
    "",
    "- inspect",
    "- patch",
    "- verify",
    "",
    "```typescript",
    ...Array.from({ length: update + 1 }, (_, index) => `const step${index} = ${index};`),
    update === STREAM_UPDATES - 1 ? "```" : "",
  ].join("\n");
}

function productChromeText(): string {
  return [
    "Sessions  › s-main › run-1",
    "Tools     ✓ inspect  ✓ patch  … verify",
    "Approval  command: mvn verify [approve] [deny]",
  ].join("\n");
}

async function measureRenderer(corpus: string, diff: string): Promise<RendererEvidence> {
  const moduleLoadStart = performance.now();
  const {
    BoxRenderable,
    DiffRenderable,
    MarkdownRenderable,
    ScrollBoxRenderable,
    SyntaxStyle,
    TextRenderable,
  } = await import("@opentui/core");
  const { createTestRenderer } = await import("@opentui/core/testing");
  const moduleLoadMs = performance.now() - moduleLoadStart;
  let rssPeak = process.memoryUsage().rss;
  const startup = await timedAsync(() => createTestRenderer({ width: WIDTH, height: HEIGHT }));
  const setup = startup.value;
  const style = SyntaxStyle.fromStyles({
    keyword: { fg: "#c792ea", bold: true },
    string: { fg: "#c3e88d" },
    comment: { fg: "#697098", italic: true },
  });
  try {
    await Bun.sleep(200);
    const rssIdleBytes = process.memoryUsage().rss;
    rssPeak = Math.max(rssPeak, rssIdleBytes);
    const idleCpuPercent = await measureIdleCpu(2_000);
    const root = new BoxRenderable(setup.renderer, { id: "root", flexDirection: "column", width: "100%", height: "100%" });
    const chrome = new TextRenderable(setup.renderer, { id: "chrome", content: productChromeText(), height: 3 });
    const scroll = new ScrollBoxRenderable(setup.renderer, { id: "transcript", flexGrow: 1, stickyScroll: true, stickyStart: "bottom" });
    root.add(scroll);
    root.add(chrome);
    setup.renderer.root.add(root);

    const transcriptInitial = await timedAsync(async () => {
      scroll.add(new TextRenderable(setup.renderer, { id: "transcript-content", content: corpus, wrapMode: "none" }));
      await setup.renderOnce();
    });
    rssPeak = Math.max(rssPeak, process.memoryUsage().rss);

    const transcriptSamples: number[] = [];
    for (let index = 0; index < STEADY_FRAMES; index++) {
      const sample = await timedAsync(() => setup.renderOnce());
      transcriptSamples.push(sample.elapsedMs);
    }

    const diffInitial = await timedAsync(async () => {
      const candidate = new DiffRenderable(setup.renderer, {
        id: "large-diff",
        diff,
        syntaxStyle: style,
        filetype: "java",
        view: "unified",
        showLineNumbers: true,
      });
      const transcript = scroll.getChildren()[0];
      if (transcript === undefined) throw new Error("OpenTUI transcript child is missing");
      scroll.remove(transcript);
      scroll.add(candidate);
      await setup.renderOnce();
    });
    rssPeak = Math.max(rssPeak, process.memoryUsage().rss);

    const markdown = new MarkdownRenderable(setup.renderer, {
      id: "streaming-markdown",
      syntaxStyle: style,
      content: "",
      streaming: true,
    });
    const diffChild = scroll.getChildren()[0];
    if (diffChild === undefined) throw new Error("OpenTUI diff child is missing");
    scroll.remove(diffChild);
    scroll.add(markdown);
    const markdownSamples: number[] = [];
    for (let index = 0; index < STREAM_UPDATES; index++) {
      const sample = await timedAsync(async () => {
        markdown.content = markdownAt(index);
        await setup.renderOnce();
      });
      markdownSamples.push(sample.elapsedMs);
      rssPeak = Math.max(rssPeak, process.memoryUsage().rss);
    }

    const resizeSamples: number[] = [];
    for (let index = 0; index < 90; index++) {
      const width = [80, 120, 160][index % 3] ?? WIDTH;
      const sample = await timedAsync(async () => {
        setup.resize(width, HEIGHT);
        await setup.renderOnce();
      });
      resizeSamples.push(sample.elapsedMs);
    }

    return {
      moduleLoadMs,
      startupMs: startup.elapsedMs,
      coldRendererReadyMs: moduleLoadMs + startup.elapsedMs,
      rssIdleBytes,
      idleCpuPercent,
      transcriptInitialMs: transcriptInitial.elapsedMs,
      transcriptSteady: quantiles(transcriptSamples),
      diffInitialMs: diffInitial.elapsedMs,
      markdownStreaming: quantiles(markdownSamples),
      resize: quantiles(resizeSamples),
      rssPeakBytes: rssPeak,
    };
  } finally {
    setup.renderer.destroy();
    style.destroy();
  }
}

const evidence = await measureRenderer(transcript(), unifiedDiff());
console.log(JSON.stringify(evidence));
