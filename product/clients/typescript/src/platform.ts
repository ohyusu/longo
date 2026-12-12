export type PlatformResult<T> =
  | { readonly supported: true; readonly value: T }
  | { readonly supported: false; readonly reason: string };

export const DEEPSEEK_PRODUCT_MODELS = [
  "deepseek-flash",
  "deepseek-v4-pro",
  // Java publishes this retained official alias so existing and new tasks can
  // explicitly select the V4 Flash identity while the default remains V4.1.
  "deepseek-v4-flash",
] as const;

export type DeepSeekProductModel = string;

export const OPENAI_PRODUCT_MODELS = [
  "gpt-5.6-terra",
  "gpt-5.6-sol",
  "gpt-5.6-luna",
] as const;

export type OpenAiProductModel = string;
export const ZHIPU_PRODUCT_MODELS = ["glm-5.2", "glm-4.7-flash"] as const;
export type ZhipuProductModel = string;
export const PRODUCT_PROVIDERS = ["deepseek", "openai", "openai-compatible", "zhipu"] as const;
export type ProductProvider = typeof PRODUCT_PROVIDERS[number];
export type ProductModel = string;
export const DEEPSEEK_REASONING_EFFORTS = ["auto", "off", "low", "high", "max"] as const;
export type DeepSeekReasoningEffort = typeof DEEPSEEK_REASONING_EFFORTS[number];

export type ProductModelCatalogSource = "live" | "cache" | "builtin";
export type ProductModelCatalogWarning = "" | "credential-required" | "refresh-failed";

export interface ProductModelCatalogInput {
  readonly provider: ProductProvider;
  /** Required for OpenAI-compatible; empty selects the Provider's official endpoint. */
  readonly baseUrl?: string;
  /** Empty uses the credential already stored by Desktop. */
  readonly apiKey: string;
  readonly forceRefresh: boolean;
}

export interface ProductModelCatalogView {
  readonly provider: ProductProvider;
  readonly models: readonly ProductModel[];
  readonly source: ProductModelCatalogSource;
  readonly fetchedAt: string;
  readonly stale: boolean;
  readonly warning: ProductModelCatalogWarning;
}

export type PlatformLocale = "zh-CN" | "en-US";
/** Empty follows the operating-system language. */
export type PlatformLocalePreference = "" | PlatformLocale;
export type PlatformMenuCommand =
  | "new-task"
  | "select-project"
  | "reveal-project"
  | "open-command-center"
  | "previous-task"
  | "next-task"
  | "open-settings"
  | "open-updates";
export type WorkspaceTransitionEvent =
  | { readonly status: "started" }
  | { readonly status: "failed" };

export interface ProductConfigurationView {
  readonly provider: ProductProvider;
  readonly model: ProductModel;
  /** DeepSeek-only; OpenAI reasoning is model-managed in this product surface. */
  readonly reasoningEffort: "" | DeepSeekReasoningEffort;
  readonly credentialConfigured: boolean;
  /** Present only for a user-configured OpenAI-compatible Responses endpoint. */
  readonly baseUrl?: string;
}

export type ProductCredentialSource = "none" | "system" | "environment";

export interface ProductProviderConnectionView {
  readonly provider: ProductProvider;
  readonly credentialConfigured: boolean;
  readonly credentialSource: ProductCredentialSource;
}

export type ProductProviderStatus = "READY" | "UNAUTHENTICATED" | "PERMISSION_DENIED" | "MODEL_UNAVAILABLE"
  | "PROVIDER_UNAVAILABLE" | "UNREACHABLE" | "INVALID_RESPONSE";

export interface ProductProviderStatusResult {
  readonly provider: ProductProvider;
  readonly model: ProductModel;
  readonly status: ProductProviderStatus;
  readonly checkedAt: string;
}

export type ProductConfigurationInput = {
  readonly provider: "deepseek";
  readonly model: DeepSeekProductModel;
  readonly reasoningEffort: DeepSeekReasoningEffort;
  /** Empty preserves the current system credential. */
  readonly apiKey: string;
} | {
  readonly provider: "openai";
  readonly model: OpenAiProductModel;
  readonly reasoningEffort: "";
  /** Empty preserves the current system credential. */
  readonly apiKey: string;
} | {
  readonly provider: "openai-compatible";
  readonly model: OpenAiProductModel;
  readonly reasoningEffort: "";
  readonly baseUrl: string;
  /** Empty preserves the current system credential. */
  readonly apiKey: string;
} | {
  readonly provider: "zhipu";
  readonly model: ZhipuProductModel;
  readonly reasoningEffort: "";
  /** Empty preserves the current system credential. */
  readonly apiKey: string;
};

export interface RecentWorkspaceView {
  readonly path: string;
  readonly name: string;
  readonly lastOpenedAt: string;
}

export interface WorkspaceFileContext {
  readonly sessionId: string;
  readonly executionEnvironment: "local" | "worktree";
}

/** Untrusted Desktop navigation hint; Java still authoritatively validates ownership. */
export function isSessionNavigationId(value: unknown): value is string {
  return typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$/u.test(value);
}

export interface PlatformBridge {
  /** One private, owner-scoped Desktop journal. Throws if it cannot be durably replaced. */
  sessionJournal?(key: string, value?: string): string | null;
  readonly host: "browser" | "desktop";
  selectWorkspace(): Promise<PlatformResult<string | null>>;
  listRecentWorkspaces(): Promise<PlatformResult<readonly RecentWorkspaceView[]>>;
  /**
   * Open a Java-projected workspace. A Desktop Host may require native user
   * confirmation when the path is not already in its local recent-project
   * allowlist. A null value means that confirmation was cancelled.
   */
  openWorkspace(path: string, sessionId?: string): Promise<PlatformResult<string | null>>;
  /** Reveal the Desktop-owned active workspace without accepting a Renderer path. */
  revealWorkspace(): Promise<PlatformResult<void>>;
  revealFile(path: string, context: WorkspaceFileContext): Promise<PlatformResult<void>>;
  openInExternalEditor(path: string, context: WorkspaceFileContext): Promise<PlatformResult<void>>;
  openExternalUrl(url: string): Promise<PlatformResult<void>>;
  /**
   * Show privacy-preserving attention copy. The optional opaque Session ID is
   * never displayed; activation is re-resolved against the current Java
   * projection before navigation.
   */
  showNotification(title: string, body: string, sessionId?: string): Promise<PlatformResult<void>>;
  setWindowTitle(title: string): Promise<PlatformResult<void>>;
  setProductLocale(
    locale: PlatformLocale,
    preference?: PlatformLocalePreference,
  ): Promise<PlatformResult<void>>;
  onMenuCommand(listener: (command: PlatformMenuCommand) => void): () => void;
  onNotificationActivated(listener: (sessionId: string) => void): () => void;
  onWorkspaceTransition(listener: (event: WorkspaceTransitionEvent) => void): () => void;
  setBadge(count: number): Promise<PlatformResult<void>>;
  getPlatform(): Promise<PlatformResult<string>>;
  getAppVersion(): Promise<PlatformResult<string>>;
  checkUpdate(): Promise<PlatformResult<{
    readonly available: boolean;
    readonly version: string;
  }>>;
  /** Restarts the local Product Host and issues a fresh one-time Renderer bootstrap. */
  restartProduct(): Promise<PlatformResult<void>>;
  restartToUpdate(): Promise<PlatformResult<void>>;
  getProductConfiguration(): Promise<PlatformResult<ProductConfigurationView | null>>;
  listProductProviderConnections(): Promise<PlatformResult<readonly ProductProviderConnectionView[]>>;
  listProductProviderModels(
    input: ProductModelCatalogInput,
  ): Promise<PlatformResult<ProductModelCatalogView>>;
  checkProductConfiguration(
    input: ProductConfigurationInput,
  ): Promise<PlatformResult<ProductProviderStatusResult>>;
  saveProductConfiguration(
    input: ProductConfigurationInput,
  ): Promise<PlatformResult<ProductConfigurationView>>;
  removeProductCredential(
    provider: ProductProvider,
  ): Promise<PlatformResult<void>>;
}

export function unsupported<T>(reason: string): PlatformResult<T> {
  return Object.freeze({ supported: false, reason });
}

export function supported<T>(value: T): PlatformResult<T> {
  return Object.freeze({ supported: true, value });
}
