import type { CodeHighlighterPlugin, HighlightOptions, HighlightResult } from "@streamdown/code";
import type { LanguageRegistration, ThemeRegistration } from "shiki/core";

export const CODE_CACHE_ENTRIES = 128;
export const CODE_CACHE_BYTES = 4 * 1024 * 1024;
export const CODE_HIGHLIGHT_CHARACTERS = 16 * 1024;
const MAX_PENDING_HIGHLIGHTS = 16;

export const SUPPORTED_CODE_LANGUAGES = [
  "bash", "c", "clojure", "cmake", "cpp", "csharp", "css", "dart", "diff",
  "docker", "elixir", "go", "graphql", "groovy", "hcl", "html", "ini", "java",
  "javascript", "json", "jsonc", "jsx", "kotlin", "lua", "makefile", "markdown",
  "objective-c", "php", "powershell", "python", "ruby", "rust", "scala", "scss",
  "shellscript", "sql", "svelte", "swift", "toml", "tsx", "typescript", "vue", "xml",
  "yaml",
] as const;

type SupportedCodeLanguage = (typeof SUPPORTED_CODE_LANGUAGES)[number];

const SUPPORTED_LANGUAGE_SET = new Set<string>(SUPPORTED_CODE_LANGUAGES);
const LANGUAGE_ALIASES: Readonly<Record<string, SupportedCodeLanguage>> = {
  "c#": "csharp",
  "c++": "cpp",
  cjs: "javascript",
  clj: "clojure",
  console: "shellscript",
  cs: "csharp",
  cts: "typescript",
  dockerfile: "docker",
  ex: "elixir",
  exs: "elixir",
  htm: "html",
  js: "javascript",
  json5: "jsonc",
  kt: "kotlin",
  kts: "kotlin",
  make: "makefile",
  md: "markdown",
  mjs: "javascript",
  mts: "typescript",
  objc: "objective-c",
  objectivec: "objective-c",
  "obj-c": "objective-c",
  ps1: "powershell",
  pwsh: "powershell",
  py: "python",
  rb: "ruby",
  rs: "rust",
  sh: "bash",
  shell: "shellscript",
  tf: "hcl",
  ts: "typescript",
  yml: "yaml",
  zsh: "bash",
};

const LANGUAGE_LOADERS: Readonly<Record<SupportedCodeLanguage, () => Promise<LanguageRegistration[]>>> = {
  bash: () => import("@shikijs/langs/bash").then(module => module.default),
  c: () => import("@shikijs/langs/c").then(module => module.default),
  clojure: () => import("@shikijs/langs/clojure").then(module => module.default),
  cmake: () => import("@shikijs/langs/cmake").then(module => module.default),
  cpp: () => import("@shikijs/langs/cpp").then(module => module.default),
  csharp: () => import("@shikijs/langs/csharp").then(module => module.default),
  css: () => import("@shikijs/langs/css").then(module => module.default),
  dart: () => import("@shikijs/langs/dart").then(module => module.default),
  diff: () => import("@shikijs/langs/diff").then(module => module.default),
  docker: () => import("@shikijs/langs/docker").then(module => module.default),
  elixir: () => import("@shikijs/langs/elixir").then(module => module.default),
  go: () => import("@shikijs/langs/go").then(module => module.default),
  graphql: () => import("@shikijs/langs/graphql").then(module => module.default),
  groovy: () => import("@shikijs/langs/groovy").then(module => module.default),
  hcl: () => import("@shikijs/langs/hcl").then(module => module.default),
  html: () => import("@shikijs/langs/html").then(module => module.default),
  ini: () => import("@shikijs/langs/ini").then(module => module.default),
  java: () => import("@shikijs/langs/java").then(module => module.default),
  javascript: () => import("@shikijs/langs/javascript").then(module => module.default),
  json: () => import("@shikijs/langs/json").then(module => module.default),
  jsonc: () => import("@shikijs/langs/jsonc").then(module => module.default),
  jsx: () => import("@shikijs/langs/jsx").then(module => module.default),
  kotlin: () => import("@shikijs/langs/kotlin").then(module => module.default),
  lua: () => import("@shikijs/langs/lua").then(module => module.default),
  makefile: () => import("@shikijs/langs/makefile").then(module => module.default),
  markdown: () => import("@shikijs/langs/markdown").then(module => module.default),
  "objective-c": () => import("@shikijs/langs/objective-c").then(module => module.default),
  php: () => import("@shikijs/langs/php").then(module => module.default),
  powershell: () => import("@shikijs/langs/powershell").then(module => module.default),
  python: () => import("@shikijs/langs/python").then(module => module.default),
  ruby: () => import("@shikijs/langs/ruby").then(module => module.default),
  rust: () => import("@shikijs/langs/rust").then(module => module.default),
  scala: () => import("@shikijs/langs/scala").then(module => module.default),
  scss: () => import("@shikijs/langs/scss").then(module => module.default),
  shellscript: () => import("@shikijs/langs/shellscript").then(module => module.default),
  sql: () => import("@shikijs/langs/sql").then(module => module.default),
  svelte: () => import("@shikijs/langs/svelte").then(module => module.default),
  swift: () => import("@shikijs/langs/swift").then(module => module.default),
  toml: () => import("@shikijs/langs/toml").then(module => module.default),
  tsx: () => import("@shikijs/langs/tsx").then(module => module.default),
  typescript: () => import("@shikijs/langs/typescript").then(module => module.default),
  vue: () => import("@shikijs/langs/vue").then(module => module.default),
  xml: () => import("@shikijs/langs/xml").then(module => module.default),
  yaml: () => import("@shikijs/langs/yaml").then(module => module.default),
};

const LIGHT_THEME = "github-light";
const DARK_THEME = "github-dark";

export function normalizeCodeLanguage(language: string): SupportedCodeLanguage | null {
  const name = language.trim().toLowerCase();
  const normalized = LANGUAGE_ALIASES[name] ?? name;
  return SUPPORTED_LANGUAGE_SET.has(normalized) ? normalized as SupportedCodeLanguage : null;
}

type Tokenizer = (options: HighlightOptions) => Promise<HighlightResult>;

/** Presentation cache only: full source identity, bounded storage and in-flight work. */
export function createBoundedCodeHighlighter(
  tokenize: Tokenizer,
  languages: CodeHighlighterPlugin["getSupportedLanguages"],
  supports: CodeHighlighterPlugin["supportsLanguage"],
  limits = { entries: CODE_CACHE_ENTRIES, bytes: CODE_CACHE_BYTES },
): CodeHighlighterPlugin {
  const cache = new Map<string, { result: HighlightResult; bytes: number }>();
  const pending = new Map<string, Promise<HighlightResult>>();
  let bytes = 0;
  return {
    name: "shiki", type: "code-highlighter",
    getThemes: () => ["github-light", "github-dark"],
    getSupportedLanguages: languages,
    supportsLanguage: supports,
    highlight(options, callback) {
      // Preserve exact text for expensive/unknown blocks; decoration is optional.
      if (!supports(options.language) || options.code.length > CODE_HIGHLIGHT_CHARACTERS
          || options.code.split("\n").some(line => line.length > 2_000)) return plainCode(options.code);
      const key = JSON.stringify([options.language, options.themes, options.code]);
      const cached = cache.get(key);
      if (cached !== undefined) {
        cache.delete(key);
        cache.set(key, cached);
        return cached.result;
      }
      let work = pending.get(key);
      if (work === undefined) {
        if (pending.size >= MAX_PENDING_HIGHLIGHTS) return plainCode(options.code);
        work = Promise.resolve().then(() => tokenize(options)).then(result => {
          // Serialized UTF-16 payload is an explicit cache budget, not a claim
          // about total V8 heap (objects/grammars are measured separately).
          const size = 2 * (key.length + JSON.stringify(result).length);
          if (size <= limits.bytes) {
            cache.set(key, { result, bytes: size });
            bytes += size;
            while (cache.size > limits.entries || bytes > limits.bytes) {
              const oldest = cache.keys().next().value;
              if (oldest === undefined) break;
              bytes -= cache.get(oldest)!.bytes;
              cache.delete(oldest);
            }
          }
          return result;
        }, () => plainCode(options.code)).finally(() => pending.delete(key));
        pending.set(key, work);
      }
      if (callback !== undefined) void work.then(callback);
      return null;
    },
  };
}

export function plainCode(code: string): HighlightResult {
  let offset = 0;
  return {
    fg: "inherit", bg: "transparent",
    tokens: code.split("\n").map(content => {
      const token = { content, offset, color: "inherit" };
      offset += content.length + 1;
      return [token];
    }),
  };
}

/** One lazy Shiki instance instead of one grammar/theme engine per language. */
export async function loadCodeHighlighter(): Promise<CodeHighlighterPlugin> {
  const [{ createHighlighterCore }, { createJavaScriptRegexEngine }] = await Promise.all([
    import("shiki/core"),
    import("shiki/engine/javascript"),
  ]);
  const highlighter = await createHighlighterCore({
    engine: createJavaScriptRegexEngine({ forgiving: true }),
  });
  const languageLoads = new Map<SupportedCodeLanguage, Promise<void>>();
  let themesLoad: Promise<void> | undefined;

  const ensureLanguage = (language: SupportedCodeLanguage): Promise<void> => {
    let loading = languageLoads.get(language);
    if (loading === undefined) {
      loading = LANGUAGE_LOADERS[language]().then(registrations =>
        highlighter.loadLanguage(...registrations));
      loading.catch(() => languageLoads.delete(language));
      languageLoads.set(language, loading);
    }
    return loading;
  };
  const ensureThemes = (): Promise<void> => {
    if (themesLoad === undefined) {
      themesLoad = Promise.all([
        import("@shikijs/themes/github-light").then(module => module.default),
        import("@shikijs/themes/github-dark").then(module => module.default),
      ]).then((themes: ThemeRegistration[]) => highlighter.loadTheme(...themes));
      themesLoad.catch(() => { themesLoad = undefined; });
    }
    return themesLoad;
  };
  return createBoundedCodeHighlighter(async ({ code, language }) => {
    const lang = normalizeCodeLanguage(language);
    if (lang === null) return plainCode(code);
    await Promise.all([ensureLanguage(lang), ensureThemes()]);
    return highlighter.codeToTokens(code, {
      lang,
      themes: {
        light: LIGHT_THEME,
        dark: DARK_THEME,
      },
    });
  }, () => [...SUPPORTED_CODE_LANGUAGES], language => normalizeCodeLanguage(language) !== null);
}
