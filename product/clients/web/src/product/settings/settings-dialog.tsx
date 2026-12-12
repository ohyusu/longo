import { useSettingsI18n } from "@/product/i18n/settings-surface-i18n";
import type {
  ApprovalGrantSummary,
  ProviderConnectionStatus,
  ProviderStatusResult,
  ProductUiPreferences,
} from "@ohyusu/longo-app-client/client";
import type {
  PlatformBridge,
  DeepSeekReasoningEffort,
  ProductConfigurationInput,
  ProductConfigurationView,
  ProductModel,
  ProductModelCatalogView,
  ProductProvider,
  ProductProviderConnectionView,
} from "@ohyusu/longo-app-client/platform";
import {
  DEEPSEEK_PRODUCT_MODELS,
  OPENAI_PRODUCT_MODELS,
  PRODUCT_PROVIDERS,
  ZHIPU_PRODUCT_MODELS,
} from "@ohyusu/longo-app-client/platform";
import type { ProductHostView } from "@ohyusu/longo-app-client/projection";
import {
  Check,
  CircleAlert,
  Cpu,
  Download,
  ExternalLink,
  KeyRound,
  LockKeyhole,
  LoaderCircle,
  MonitorCog,
  RefreshCw,
  ShieldCheck,
  SlidersHorizontal,
  Trash2,
  Wifi,
} from "lucide-react";
import { useEffect, useRef, useState, type ReactNode } from "react";
import { Button } from "@/foundation/ui/button";
import { ConfirmationDialog } from "@/foundation/ui/confirmation-dialog";
import { Dialog } from "@/foundation/ui/dialog";
import { cx } from "@/foundation/ui/cx";
import { createDeferredComponent } from "@/foundation/ui/deferred-component";
import { DeferredFeatureFailure } from "@/product/loading/deferred-feature-failure";
import {
  loadProductI18n,
  platformReason,
  reasoningEffortLabel,
} from "@/product/i18n/product-i18n";
import {
  modelProfileCapabilityLabel,
  modelProfilePricingLabel,
  productModelLabel,
  productProviderLabel,
  productReasoningEffortLabel,
} from "@/product/model/model-profile-presentation";
import type { UpdateState } from "./settings-update-section";

const DeferredSettingsAppearanceSection = createDeferredComponent(
  () => Promise.all([
    import("@/product/settings/settings-appearance-section"),
    // Appearance owns the only language selector. Warm the alternate local
    // catalog before exposing it, but keep theme/layout controls available if
    // an installation is corrupt; Workbench retains the current language and
    // reports that failure instead of committing a mixed-language preference.
    loadProductI18n("en-US").catch(() => undefined),
  ]).then(([module]) => module.default),
  {
    pending: () => <SettingsSectionFallback />,
    failed: (_props, onRetry) => <SettingsSectionModuleFailure section="appearance" onRetry={onRetry} />,
  },
);
const DeferredSettingsAccessSection = createDeferredComponent(
  () => import("./settings-access-section").then((module) => module.SettingsAccessSection),
  {
    pending: () => <SettingsSectionFallback />,
    failed: (_props, onRetry) => <SettingsSectionModuleFailure section="access" onRetry={onRetry} />,
  },
);
const DeferredSettingsUpdateSection = createDeferredComponent(
  () => import("./settings-update-section").then((module) => module.SettingsUpdateSection),
  {
    pending: () => <SettingsSectionFallback />,
    failed: (_props, onRetry) => <SettingsSectionModuleFailure section="updates" onRetry={onRetry} />,
  },
);
const MODEL_HELP_CLASS = "m-0 text-xs leading-4 text-[var(--muted-foreground)]";
const SECTION_HEADING_CLASS = "mb-4 flex items-center gap-2 text-sm font-semibold";

export type SettingsSection = "appearance" | "model" | "access" | "updates";

type ConfigurationFeedback =
  | { readonly kind: "message"; readonly key: Parameters<ReturnType<typeof useSettingsI18n>["t"]>[0];
      readonly provider?: ProductProvider }
  | { readonly kind: "platform"; readonly reason: string };

function SettingsSectionModuleFailure({
  section,
  onRetry,
}: {
  readonly section: "appearance" | "access" | "updates";
  readonly onRetry: () => void;
}) {
  const { t } = useSettingsI18n();
  const labels = {
    appearance: "settings.appearance",
    access: "settings.grants",
    updates: "settings.updates",
  } as const;
  return <div className="min-h-32 rounded-xl border bg-[var(--card)]">
    <DeferredFeatureFailure label={t(labels[section])} onRetry={onRetry} />
  </div>;
}

export function SettingsDialog({
  platform,
  open,
  onOpenChange,
  initialSection = "model",
  initialProvider,
  preferences,
  onPreferencesChange,
  runtimeProfile,
  activeSessionProfile,
  configurationRestartBlocked = false,
  sessionId,
  listApprovalGrants,
  revokeApprovalGrant,
  checkProviderStatus,
}: {
  readonly platform: PlatformBridge;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly initialSection?: SettingsSection;
  readonly initialProvider?: ProductProvider;
  readonly preferences: ProductUiPreferences;
  readonly onPreferencesChange: (preferences: ProductUiPreferences) => void;
  readonly runtimeProfile: ProductHostView;
  readonly activeSessionProfile?: {
    readonly provider: string;
    readonly model: string;
    readonly reasoningEffort: string;
  };
  readonly configurationRestartBlocked?: boolean;
  readonly sessionId: string;
  readonly listApprovalGrants: (
    sessionId: string,
  ) => Promise<readonly ApprovalGrantSummary[]>;
  readonly revokeApprovalGrant: (
    sessionId: string,
    scopeId: string,
  ) => Promise<boolean>;
  readonly checkProviderStatus?: () => Promise<ProviderStatusResult>;
}) {
  const i18n = useSettingsI18n();
  const { t } = i18n;
  const [configuration, setConfiguration] = useState<ProductConfigurationView | null>();
  const [connections, setConnections] = useState<readonly ProductProviderConnectionView[]>();
  const [provider, setProvider] = useState<ProductProvider>("deepseek");
  // Match the Product Host's first-run default: Flash keeps the initial setup
  // responsive and cost-conscious while Pro remains an explicit choice.
  const [model, setModel] = useState<ProductModel>("deepseek-flash");
  const [effort, setEffort] = useState<DeepSeekReasoningEffort>("auto");
  const [apiKey, setApiKey] = useState("");
  const [baseUrl, setBaseUrl] = useState("");
  const [feedback, setFeedback] = useState<ConfigurationFeedback>();
  const status = feedback === undefined ? "" : feedback.kind === "platform"
    ? platformReason(i18n, feedback.reason)
    : t(feedback.key, feedback.provider === undefined
      ? undefined : { provider: productProviderLabel(i18n, feedback.provider) });
  const [statusTone, setStatusTone] = useState<ConfigurationStatusTone>("neutral");
  const [busy, setBusy] = useState(false);
  const [grants, setGrants] = useState<readonly ApprovalGrantSummary[] | null>();
  const [grantStatus, setGrantStatus] = useState("");
  const [grantRefresh, setGrantRefresh] = useState(0);
  const [revokingGrant, setRevokingGrant] = useState<string>();
  // This view owns observations only; a dispatched revoke keeps its original Session.
  const grantObservation = useRef<{
    readonly sessionId: string;
    revokingScopeId: string | undefined;
  } | undefined>(undefined);
  const [removeConfirmationOpen, setRemoveConfirmationOpen] = useState(false);
  const [updateConfirmationOpen, setUpdateConfirmationOpen] = useState(false);
  const [section, setSection] = useState<SettingsSection>(initialSection);
  const [providerCheck, setProviderCheck] = useState<ProviderCheckState>({ phase: "idle" });
  const [modelCatalog, setModelCatalog] = useState<ProductModelCatalogView>();
  const [modelCatalogLoading, setModelCatalogLoading] = useState(false);
  const [appVersion, setAppVersion] = useState<string>();
  const [updateState, setUpdateState] = useState<UpdateState>({ phase: "idle" });
  const configurationEdited = useRef(false);
  const providerCheckRevision = useRef(0);
  const modelCatalogRevision = useRef(0);
  const mutationOwner = useRef({ epoch: 0, next: 0, pending: undefined as number | undefined,
    writeDispatched: false, open: false });
  const restartBlocked = useRef(configurationRestartBlocked);
  restartBlocked.current = configurationRestartBlocked;
  const [configurationRefresh, setConfigurationRefresh] = useState(0);
  useEffect(() => {
    const owner = mutationOwner.current;
    owner.epoch += 1;
    owner.open = open;
    if (open && owner.pending === undefined) setBusy(false);
    return () => {
      owner.epoch += 1;
      owner.open = false;
      // Reads cannot commit after losing ownership. Only an already dispatched
      // secure-store write must settle before another mutation can begin.
      if (!owner.writeDispatched) owner.pending = undefined;
      providerCheckRevision.current += 1;
      modelCatalogRevision.current += 1;
    };
  }, [open, platform]);
  const beginMutation = () => {
    const owner = mutationOwner.current;
    if (!owner.open || owner.pending !== undefined) return undefined;
    const ticket = { id: ++owner.next, epoch: owner.epoch };
    owner.pending = ticket.id;
    owner.writeDispatched = false;
    setBusy(true);
    return ticket;
  };
  const ownsMutation = (ticket: { id: number; epoch: number }) => {
    const owner = mutationOwner.current;
    return owner.open && owner.epoch === ticket.epoch && owner.pending === ticket.id;
  };
  const finishMutation = (ticket: { id: number; epoch: number }) => {
    const owner = mutationOwner.current;
    if (owner.pending !== ticket.id) return;
    owner.pending = undefined;
    owner.writeDispatched = false;
    if (!owner.open) return;
    setBusy(false);
    // Earlier reads lost their mutation generation; pending reads were deferred.
    // Observe current facts after every outcome without reclassifying the command.
    setConfigurationRefresh((revision) => revision + 1);
  };
  const providerName = productProviderLabel(i18n, provider);
  const selectedConnection = connections?.find((connection) => connection.provider === provider);
  const credentialConfigured = selectedConnection?.credentialConfigured
    ?? (configuration?.provider === provider && configuration.credentialConfigured);
  const credentialRequired = configuration !== undefined && !credentialConfigured;
  const configurationDraftPending = configuration !== undefined && (configuration === null
    || configuration.provider !== provider
    || configuration.model !== model
    || (provider === "openai-compatible" && (configuration.baseUrl ?? "") !== baseUrl.trim())
    || (provider === "deepseek" && configuration.reasoningEffort !== effort)
    || apiKey.trim().length > 0);
  const canSaveConfiguration = configuration !== undefined
    && isProductModelId(model)
    && (provider !== "openai-compatible" || isCompatibleBaseUrl(baseUrl.trim()))
    && (!credentialRequired || apiKey.trim().length > 0);
  const invalidateProviderCheck = () => {
    providerCheckRevision.current += 1;
    setProviderCheck({ phase: "idle" });
  };

  useEffect(() => {
    if (open) setSection(initialSection);
  }, [initialSection, open]);

  useEffect(() => {
    if (!open) return;
    setProviderCheck({ phase: "idle" });
    const connectedProfile = runtimeProductProfile(runtimeProfile, initialProvider);
    if (connectedProfile !== undefined && !configurationEdited.current) {
      setProvider(connectedProfile.provider);
      setModel(connectedProfile.model);
      setBaseUrl(connectedProfile.baseUrl ?? "");
      const connectedEffort = connectedProfile.reasoningEffort;
      if (isDeepSeekReasoningEffort(connectedEffort)) setEffort(connectedEffort);
    } else if (initialProvider !== undefined && !configurationEdited.current) {
      setProvider(initialProvider);
      setModel(initialProvider === "openai"
        ? OPENAI_PRODUCT_MODELS[0]
        : initialProvider === "zhipu"
          ? ZHIPU_PRODUCT_MODELS[0]
          : initialProvider === "deepseek" ? DEEPSEEK_PRODUCT_MODELS[0] : "");
      setBaseUrl("");
    }
  }, [initialProvider, open, runtimeProfile]);

  useEffect(() => {
    const owner = mutationOwner.current;
    // A prop/locale change during a mutation defers observation until it settles.
    if (!open || owner.pending !== undefined) return;
    const observedEpoch = owner.epoch;
    const observedMutation = owner.next;
    let active = true;
    const ownsObservation = () => active && owner.open && owner.epoch === observedEpoch
      && owner.next === observedMutation && owner.pending === undefined;
    // Observations refresh facts; once a command owns feedback they cannot replace
    // its failure, unknown outcome, or success with an unrelated read message.
    const ownsFeedback = observedMutation === 0;
    if (ownsFeedback) {
      setFeedback({ kind: "message", key: "settings.configReading" });
      setStatusTone("progress");
    }
    void platform.listProductProviderConnections().then((result) => {
      if (!ownsObservation() || !result.supported) return;
      setConnections(result.value);
      if (ownsFeedback && initialProvider !== undefined && !configurationEdited.current) {
        const connection = result.value.find((candidate) => candidate.provider === initialProvider);
        setFeedback({ kind: "message",
          key: connection?.credentialConfigured ? "settings.keyConfigured" : "settings.keyMissing",
          provider: initialProvider });
        setStatusTone(connection?.credentialConfigured ? "success" : "warning");
      }
    });
    void platform.getProductConfiguration().then((result) => {
      if (!ownsObservation()) return;
      if (!result.supported) {
        setConfiguration(undefined);
        if (ownsFeedback) showPlatformError(result.reason, runtimeProfile.available || platform.host === "browser" ? "neutral" : "error");
        return;
      }
      setConfiguration(result.value);
      if (result.value !== null) {
        if (!configurationEdited.current
          && (initialProvider === undefined || result.value.provider === initialProvider)) {
          setProvider(result.value.provider);
          setModel(result.value.model);
          setBaseUrl(result.value.baseUrl ?? "");
          const configuredEffort = result.value.reasoningEffort;
          if (isDeepSeekReasoningEffort(configuredEffort)) setEffort(configuredEffort);
        }
        if (ownsFeedback && (initialProvider === undefined || result.value.provider === initialProvider)) {
          setFeedback({ kind: "message",
            key: result.value.credentialConfigured ? "settings.keyConfigured" : "settings.keyMissing",
            provider: result.value.provider });
          setStatusTone(result.value.credentialConfigured ? "success" : "warning");
        }
      } else if (ownsFeedback) {
        setFeedback({ kind: "message", key: "settings.keyMissing", provider: initialProvider ?? "deepseek" });
        setStatusTone("warning");
      }
    });
    return () => {
      active = false;
    };
  }, [configurationRefresh, i18n, initialProvider, open, platform, runtimeProfile, t]);

  useEffect(() => {
    if (!open) return;
    let active = true;
    setModelCatalog(undefined);
    // Never submit a partially typed key. Its directory must be explicitly
    // refreshed or confirmed while saving the exact current configuration.
    if (apiKey.length > 0) {
      modelCatalogRevision.current++;
      setModelCatalogLoading(false);
      return;
    }
    const revision = modelCatalogRevision.current + 1;
    modelCatalogRevision.current = revision;
    setModelCatalogLoading(true);
    void platform.listProductProviderModels({
      provider,
      baseUrl: provider === "openai-compatible" ? baseUrl.trim() : "",
      apiKey: "",
      forceRefresh: false,
    }).then((result) => {
      if (!active || modelCatalogRevision.current !== revision) return;
      setModelCatalog(result.supported ? result.value : undefined);
    }).finally(() => {
      if (active && modelCatalogRevision.current === revision) setModelCatalogLoading(false);
    });
    return () => {
      active = false;
    };
  }, [apiKey, baseUrl, open, platform, provider]);

  useEffect(() => {
    if (open) return;
    configurationEdited.current = false;
    setApiKey("");
    setRemoveConfirmationOpen(false);
    setUpdateConfirmationOpen(false);
  }, [open]);

  useEffect(() => {
    if (!open || platform.host !== "desktop") return;
    let active = true;
    setAppVersion(undefined);
    setUpdateState({ phase: "idle" });
    void platform.getAppVersion().then((result) => {
      if (!active) return;
      setAppVersion(result.supported ? result.value : undefined);
    });
    return () => {
      active = false;
    };
  }, [open, platform]);

  useEffect(() => {
    if (!open) return;
    const observation = { sessionId, revokingScopeId: undefined as string | undefined };
    grantObservation.current = observation;
    const ownsObservation = () => grantObservation.current === observation;
    const retireObservation = () => {
      if (ownsObservation()) grantObservation.current = undefined;
    };
    setGrants(undefined);
    setRevokingGrant(undefined);
    if (sessionId.length === 0) {
      setGrants([]);
      setGrantStatus(t("settings.grantsNewSession"));
      return retireObservation;
    }
    setGrantStatus(t("settings.grantsReading"));
    void listApprovalGrants(sessionId).then((values) => {
      if (!ownsObservation()) return;
      setGrants(values);
      setGrantStatus(values.length === 0
        ? t("settings.grantsNoneForSession")
        : t("settings.grantsCount", { count: values.length }));
    }).catch(() => {
      if (!ownsObservation()) return;
      setGrants(null);
      setGrantStatus(t("settings.grantsReadFailed"));
    });
    return retireObservation;
  }, [grantRefresh, listApprovalGrants, open, sessionId, t]);

  const showPlatformError = (reason: string, tone: "neutral" | "error" = "error") => {
    setFeedback({ kind: "platform", reason });
    setStatusTone(tone);
  };

  const save = async () => {
    const ticket = beginMutation();
    if (ticket === undefined) return;
    setFeedback({ kind: "message", key: configurationRestartBlocked ? "settings.savingDeferred" : "settings.saving" });
    setStatusTone("progress");
    try {
      const input = productConfigurationInput(provider, model, effort, apiKey, baseUrl);
      const checked = await platform.checkProductConfiguration(input);
      if (!ownsMutation(ticket)) return;
      if (!checked.supported) {
        setProviderCheck({ phase: "error" });
        showPlatformError(checked.reason);
        return;
      }
      setProviderCheck({ phase: "result", result: checked.value });
      const permissionUnverified = checked.value.status === "PERMISSION_DENIED";
      if (checked.value.status !== "READY" && !permissionUnverified) {
        setFeedback({ kind: "message", key: checked.value.status === "UNAUTHENTICATED"
          ? input.apiKey.length > 0
            ? "settings.validationRejectedNewKey"
            : "settings.validationRejected"
          : checked.value.status === "MODEL_UNAVAILABLE" ? "settings.validationModelUnavailable"
          : checked.value.status === "INVALID_RESPONSE" ? "settings.validationInvalidResponse"
          : "settings.validationNotReady" });
        setStatusTone("error");
        return;
      }
      if (!permissionUnverified) {
        const catalogResult = await platform.listProductProviderModels({
          provider,
          baseUrl: provider === "openai-compatible" ? baseUrl.trim() : "",
          apiKey: input.apiKey,
          forceRefresh: true,
        });
        if (!ownsMutation(ticket)) return;
        if (catalogResult.supported) setModelCatalog(catalogResult.value);
      }
      mutationOwner.current.writeDispatched = true;
      const result = await platform.saveProductConfiguration(input);
      if (!ownsMutation(ticket)) return;
      if (!result.supported) {
        showPlatformError(result.reason);
        return;
      }
      setApiKey("");
      setConfiguration(result.value);
      setConnections((current) => current?.map((connection) => connection.provider === provider
        ? { ...connection, credentialConfigured: true, credentialSource: connection.credentialSource === "environment"
          ? "environment" : "system" }
        : connection));
      configurationEdited.current = false;
      if (configurationRestartBlocked || restartBlocked.current) {
        setFeedback({ kind: "message", key: "settings.savedRestartDeferred" });
        setStatusTone("success");
        return;
      }
      setFeedback({ kind: "message", key: permissionUnverified ? "settings.savedPermissionUnverified" : "settings.saved" });
      setStatusTone(permissionUnverified ? "warning" : "success");
      const restarted = await platform.restartProduct();
      if (!ownsMutation(ticket)) return;
      if (!restarted.supported) {
        setFeedback({ kind: "message", key: restarted.reason === "desktop.productRestartBusy"
          ? "settings.savedRestartDeferred" : "settings.savedRestartFailed" });
        setStatusTone("warning");
      }
    } catch {
      if (!ownsMutation(ticket)) return;
      setFeedback({ kind: "message", key: "settings.saveFailed" });
      setStatusTone("error");
    } finally {
      finishMutation(ticket);
    }
  };

  const remove = async () => {
    const ticket = beginMutation();
    if (ticket === undefined) return;
    setRemoveConfirmationOpen(false);
    try {
      mutationOwner.current.writeDispatched = true;
      const result = await platform.removeProductCredential(provider);
      if (!ownsMutation(ticket)) return;
      if (!result.supported) {
        showPlatformError(result.reason);
        return;
      }
      setConfiguration((current) => current === null || current === undefined
        ? current
        : current.provider === provider ? { ...current, credentialConfigured: false } : current);
      setConnections((current) => current?.map((connection) => connection.provider === provider
        ? { ...connection, credentialConfigured: false, credentialSource: "none" }
        : connection));
      setFeedback({ kind: "message", key: "settings.keyRemoved", provider });
      setStatusTone("success");
    } catch {
      if (!ownsMutation(ticket)) return;
      setFeedback({ kind: "message", key: "settings.keyAccessFailed" });
      setStatusTone("error");
    } finally {
      finishMutation(ticket);
    }
  };

  const revokeGrant = async (scopeId: string) => {
    const observation = grantObservation.current;
    if (!open || observation === undefined || observation.sessionId !== sessionId
      || observation.sessionId.length === 0 || observation.revokingScopeId !== undefined) return;
    observation.revokingScopeId = scopeId;
    const ownsObservation = () => grantObservation.current === observation;
    setRevokingGrant(scopeId);
    setGrantStatus(t("settings.grantRevoking"));
    let revocationConfirmed = false;
    try {
      const revoked = await revokeApprovalGrant(observation.sessionId, scopeId);
      revocationConfirmed = true;
      if (!ownsObservation()) return;
      if (!revoked) {
        setGrantStatus(t("settings.grantAlreadyGone"));
      } else {
        setGrantStatus(t("settings.grantRevoked"));
      }
      const values = await listApprovalGrants(observation.sessionId);
      if (ownsObservation()) setGrants(values);
    } catch {
      if (!ownsObservation()) return;
      setGrants(null);
      setGrantStatus(t(revocationConfirmed
        ? "settings.grantsRefreshFailed"
        : "settings.grantRevokeUnconfirmed"));
    } finally {
      observation.revokingScopeId = undefined;
      if (ownsObservation()) setRevokingGrant(undefined);
    }
  };

  const retryGrants = () => {
    const observation = grantObservation.current;
    if (!open || grants !== null || observation === undefined
      || observation.sessionId !== sessionId || observation.revokingScopeId !== undefined) return;
    setGrantRefresh((revision) => revision + 1);
  };

  const openProviderKeyPage = async () => {
    const result = await platform.openExternalUrl(
      provider === "openai"
        ? "https://platform.openai.com/api-keys"
        : provider === "zhipu"
          ? "https://open.bigmodel.cn/usercenter/apikeys"
          : "https://platform.deepseek.com/api_keys",
    );
    if (!result.supported) showPlatformError(result.reason);
  };

  const checkConnection = async () => {
    if (providerCheck.phase === "checking") return;
    const revision = providerCheckRevision.current + 1;
    providerCheckRevision.current = revision;
    setProviderCheck({ phase: "checking" });
    try {
      const input = productConfigurationInput(provider, model, effort, apiKey, baseUrl);
      const checked = await platform.checkProductConfiguration(input);
      if (providerCheckRevision.current !== revision) return;
      if (checked.supported) {
        setProviderCheck({ phase: "result", result: checked.value });
      } else if (checkProviderStatus !== undefined
        && (checked.reason === "browserCredentials" || checked.reason === "desktop.productLauncherMissing")
        && apiKey.length === 0
        && (configuration?.baseUrl ?? "").trim() === baseUrl.trim()
        && configuration?.provider === provider
        && configuration.model === model) {
        const result = await checkProviderStatus();
        if (providerCheckRevision.current === revision) {
          setProviderCheck({ phase: "result", result });
        }
      } else {
        setProviderCheck({ phase: "error" });
      }
    } catch {
      if (providerCheckRevision.current === revision) setProviderCheck({ phase: "error" });
    }
  };

  const refreshModelCatalog = async (forceRefresh: boolean) => {
    if (modelCatalogLoading) return;
    const revision = modelCatalogRevision.current + 1;
    modelCatalogRevision.current = revision;
    const requestedProvider = provider;
    setModelCatalogLoading(true);
    try {
      const result = await platform.listProductProviderModels({
        provider: requestedProvider,
        baseUrl: requestedProvider === "openai-compatible" ? baseUrl.trim() : "",
        apiKey: apiKey.trim(),
        forceRefresh,
      });
      if (modelCatalogRevision.current === revision && result.supported
        && result.value.provider === requestedProvider) setModelCatalog(result.value);
    } finally {
      if (modelCatalogRevision.current === revision) setModelCatalogLoading(false);
    }
  };

  const checkForUpdate = async () => {
    if (updateState.phase === "checking" || updateState.phase === "installing") return;
    setUpdateState({ phase: "checking" });
    try {
      const result = await platform.checkUpdate();
      setUpdateState(result.supported
        ? { phase: result.value.available ? "available" : "current", version: result.value.version }
        : { phase: "error", reason: result.reason });
    } catch {
      setUpdateState({ phase: "error", reason: "desktop.updateCheckFailed" });
    }
  };

  const installUpdate = async () => {
    setUpdateConfirmationOpen(false);
    if (configurationRestartBlocked || updateState.phase !== "available") return;
    const version = updateState.version;
    setUpdateState({ phase: "installing", version });
    try {
      const result = await platform.restartToUpdate();
      if (!result.supported) setUpdateState({ phase: "error", reason: result.reason });
    } catch {
      setUpdateState({ phase: "error", reason: "desktop.updateInstallFailed" });
    }
  };
  const configurationStatus = (
    <p
      className={`${configuration === undefined ? "mb-3" : "mt-3"} flex items-start gap-2 rounded-lg border p-3 text-xs leading-5 ${configurationStatusClass(statusTone)}`}
      role="status"
      data-configuration-status={statusTone}
    >
      <ConfigurationStatusIcon tone={statusTone} />
      {status}
    </p>
  );

  return (
    <>
      <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) setRemoveConfirmationOpen(false);
        onOpenChange(nextOpen);
      }}
      title={t("settings.title")}
      description={t(platform.host === "desktop"
        ? "settings.description.desktop"
        : "settings.description.browser")}
      closeLabel={t("dialog.close")}
      icon={<MonitorCog className="size-4" />}
      size="wide"
    >
      <div className="grid h-[min(42rem,calc(100dvh-7.5rem))] min-h-0 grid-cols-[10.5rem_minmax(0,1fr)] overflow-hidden max-sm:grid-cols-1 max-sm:grid-rows-[auto_minmax(0,1fr)]">
        <nav className="flex flex-col gap-1 border-r bg-[var(--sidebar)] p-2 max-sm:flex-row max-sm:overflow-x-auto max-sm:border-b max-sm:border-r-0" aria-label={t("settings.sections")}>
          <SettingsNavButton active={section === "model"} icon={<KeyRound />} label={t("settings.provider")} onClick={() => setSection("model")} />
          <SettingsNavButton active={section === "appearance"} icon={<SlidersHorizontal />} label={t("settings.appearance")} onClick={() => setSection("appearance")} />
          <SettingsNavButton active={section === "access"} icon={<ShieldCheck />} label={t("settings.grants")} onClick={() => setSection("access")} />
          {platform.host === "desktop" && <SettingsNavButton active={section === "updates"} icon={<RefreshCw />} label={t("settings.updates")} onClick={() => setSection("updates")} />}
        </nav>
        <div className="min-h-0 min-w-0 overflow-y-auto p-5 max-sm:p-4" data-settings-scroll>
              {section === "appearance" && (
                <DeferredSettingsAppearanceSection
                  preferences={preferences}
                  desktop={platform.host === "desktop"}
                  onPreferencesChange={onPreferencesChange}
                />
              )}

              <section aria-labelledby="provider-title" className={cx(section !== "model" && "hidden")}>
                <h2 id="provider-title" className={SECTION_HEADING_CLASS}>
                  <KeyRound className="size-3.5 text-[var(--primary)]" /> {t("settings.provider")}
                </h2>
                {configuration === undefined && configurationStatus}
                {configuration === undefined && runtimeProfile.available && (
                  <p
                    className="mb-3 flex items-start gap-2 rounded-lg border border-[var(--success)]/25 bg-[var(--success)]/7 p-3 text-xs leading-5 text-[var(--foreground)]"
                    data-runtime-credential-protected
                  >
                    <ShieldCheck aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-[var(--success)]" />
                    {t("settings.runtimeCredentialProtected")}
                  </p>
                )}
                {activeSessionProfile !== undefined ? (
                  <div
                    className="mb-3 flex items-start gap-3 rounded-lg border bg-[var(--surface-raised)] p-3"
                    data-current-task-profile
                  >
                    <LockKeyhole className="mt-0.5 size-3.5 shrink-0 text-[var(--muted-foreground)]" aria-hidden="true" />
                    <span className="min-w-0 flex-1">
                      <span className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
                        <span className="text-xs font-medium">{t("settings.currentTaskProfile")}</span>
                        <span className="text-xs font-semibold">
                          {productProviderLabel(i18n, activeSessionProfile.provider)} ·{" "}
                          {productModelLabel(activeSessionProfile.model)}
                          {activeSessionProfile.reasoningEffort.length > 0
                            ? ` · ${productReasoningEffortLabel(i18n, activeSessionProfile.reasoningEffort)}`
                            : ""}
                        </span>
                      </span>
                      <span className="mt-1 block text-xs leading-4 text-[var(--muted-foreground)]">
                        {t("settings.currentTaskImmutable")}
                      </span>
                    </span>
                  </div>
                ) : null}
                <fieldset
                  className="mb-3 grid gap-2 border-0 p-0 disabled:opacity-60"
                  disabled={busy || configuration === undefined}
                >
                  <legend className="mb-1 text-xs text-[var(--muted-foreground)]">{t("settings.providerName")}</legend>
                  <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
                    {PRODUCT_PROVIDERS.map((value) => (
                      <label
                        key={value}
                        className="flex cursor-pointer items-center gap-2 rounded-lg border bg-[var(--card)] px-3 py-2 text-xs font-medium transition-colors has-[:checked]:border-[var(--primary)] has-[:checked]:bg-[var(--primary)]/8 has-[:disabled]:cursor-not-allowed has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-[var(--ring)]"
                      >
                        <input
                          type="radio"
                          name="product-provider"
                          value={value}
                          checked={provider === value}
                          disabled={busy || configuration === undefined}
                          onChange={() => {
                            configurationEdited.current = true;
                            providerCheckRevision.current += 1;
                            modelCatalogRevision.current += 1;
                            setProvider(value);
                            setModel(value === "openai" || value === "openai-compatible"
                              ? OPENAI_PRODUCT_MODELS[0]
                              : value === "zhipu" ? ZHIPU_PRODUCT_MODELS[0] : DEEPSEEK_PRODUCT_MODELS[0]);
                            setBaseUrl("");
                            setApiKey("");
                            setModelCatalog(undefined);
                            setProviderCheck({ phase: "idle" });
                            const connection = connections?.find((candidate) => candidate.provider === value);
                            setFeedback({ kind: "message",
                              key: connection?.credentialConfigured ? "settings.keyConfigured" : "settings.keyMissing",
                              provider: value });
                            setStatusTone(connection?.credentialConfigured ? "success" : "warning");
                          }}
                          className="size-3.5 accent-[var(--primary)]"
                        />
                        {productProviderLabel(i18n, value)}
                        {connections?.find((connection) => connection.provider === value)?.credentialConfigured
                          ? <Check aria-label={t("settings.credentialSaved")} className="ml-auto size-3 text-[var(--success)]" />
                          : null}
                      </label>
                    ))}
                  </div>
                </fieldset>
                {configuration !== undefined && (
                  <div className="mb-4 grid gap-2 rounded-lg border bg-[var(--surface-raised)] p-3">
                    <p className="m-0 text-xs font-medium">
                      {t("settings.providerCredential", { provider: providerName })}
                    </p>
                    <p className={MODEL_HELP_CLASS}>
                      {t("settings.providerCredentialHelp", { provider: providerName })}
                    </p>
                    {provider === "openai-compatible" && (
                      <>
                        <SettingLabel label={t("settings.compatibleBaseUrl")}>
                          <input
                            value={baseUrl}
                            onChange={(event) => {
                              configurationEdited.current = true;
                              invalidateProviderCheck();
                              setBaseUrl(event.target.value);
                            }}
                            type="url"
                            required
                            maxLength={2_048}
                            placeholder={t("settings.compatibleBaseUrlPlaceholder")}
                            spellCheck={false}
                            autoComplete="url"
                            disabled={busy}
                            className="h-9 rounded-md border bg-[var(--input)] px-2 font-mono text-xs disabled:cursor-not-allowed disabled:opacity-60"
                          />
                        </SettingLabel>
                        <p className={MODEL_HELP_CLASS}>
                          {t("settings.compatibleBaseUrlHelp")}
                        </p>
                      </>
                    )}
                    <SettingLabel
                      label={t(credentialConfigured
                        ? "settings.replaceKey"
                        : "settings.newKey")}
                    >
                      <input
                        value={apiKey}
                        onChange={(event) => {
                          configurationEdited.current = true;
                          invalidateProviderCheck();
                          modelCatalogRevision.current++;
                          setModelCatalog(undefined);
                          setModelCatalogLoading(false);
                          setApiKey(event.target.value);
                        }}
                        type="password"
                        required={credentialRequired}
                        aria-required={credentialRequired}
                        autoComplete="new-password"
                        maxLength={16_384}
                        placeholder={selectedConnection?.credentialSource === "environment"
                          ? t("settings.environmentCredentialShort")
                          : credentialConfigured ? t("settings.keepKey")
                          : t(provider === "openai" || provider === "openai-compatible"
                            ? "settings.enterKey.openai"
                            : provider === "zhipu" ? "settings.enterKey.zhipu" : "settings.enterKey.deepseek")}
                        disabled={busy || selectedConnection?.credentialSource === "environment"}
                        className="h-9 rounded-md border bg-[var(--input)] px-2 text-xs disabled:cursor-not-allowed disabled:opacity-60"
                      />
                    </SettingLabel>
                    {provider !== "openai-compatible" && <button
                      type="button"
                      onClick={() => void openProviderKeyPage()}
                      className="flex w-fit items-center gap-1.5 text-xs text-[var(--primary)] underline-offset-4 hover:underline focus-visible:rounded-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--ring)]"
                    >
                      {t(provider === "openai"
                        ? "settings.getKey.openai"
                        : provider === "zhipu" ? "settings.getKey.zhipu" : "settings.getKey.deepseek")} <ExternalLink className="size-3" />
                    </button>}
                  </div>
                )}
                {(platform.host === "desktop" || checkProviderStatus !== undefined) && (
                  <ProviderConnectionCard
                    state={providerCheck}
                    model={model}
                    i18n={i18n}
                    draftPending={configurationDraftPending}
                    disabled={busy || !canSaveConfiguration || configurationRestartBlocked}
                    {...(configurationRestartBlocked
                      ? { disabledReason: t("settings.connection.runActive") }
                      : {})}
                    onCheck={() => void checkConnection()}
                  />
                )}
                <div className="flex min-w-0 flex-col gap-4">
                  <fieldset
                    className="m-0 min-w-0 grid gap-2 border-0 p-0 disabled:opacity-60"
                    disabled={busy || configuration === undefined}
                  >
                    <legend className="mb-1 text-xs text-[var(--muted-foreground)]">{t("settings.newTaskDefaults")}</legend>
                    <div className="flex items-center justify-between gap-3">
                      <span className="text-xs text-[var(--muted-foreground)]">
                        {modelCatalogLoading
                          ? t("settings.modelCatalogLoading")
                          : modelCatalog === undefined
                            ? t("settings.modelCatalogBuiltin")
                            : t(modelCatalog.source === "live"
                              ? "settings.modelCatalogLive"
                              : modelCatalog.source === "cache"
                                ? "settings.modelCatalogCache"
                                : "settings.modelCatalogBuiltin")}
                      </span>
                      <button
                        type="button"
                        disabled={busy || modelCatalogLoading || configuration === undefined}
                        onClick={() => void refreshModelCatalog(true)}
                        className="flex shrink-0 items-center gap-1 text-xs text-[var(--primary)] disabled:opacity-50"
                      >
                        <RefreshCw className={cx("size-3", modelCatalogLoading && "animate-spin")} />
                        {t("settings.modelCatalogRefresh")}
                      </button>
                    </div>
                    {modelCatalog !== undefined && modelCatalog.warning !== "" && (
                      <p className="m-0 text-xs leading-4 text-[var(--warning)]" role="status">
                        {t(modelCatalog.warning === "credential-required"
                          ? "settings.modelCatalogCredential"
                          : "settings.modelCatalogStale")}
                      </p>
                    )}
                    {modelCatalog?.source === "live" && !modelCatalog.models.includes(model) && (
                      <p className="m-0 text-xs leading-4 text-[var(--warning)]" role="status">
                        {t("settings.selectedModelNotListed")}
                      </p>
                    )}
                    <div className="grid min-w-0 grid-cols-1 gap-2 sm:grid-cols-2">
                      {productModels(provider, modelCatalog, model).map((value) => {
                        const profile = publishedModelProfile(runtimeProfile, provider, value, effort);
                        const metadata = profile === undefined
                          ? undefined
                          : modelProfilePricingLabel(i18n, profile);
                        return (
                          <ModelChoice
                            key={value}
                            value={value}
                            selected={model === value}
                            title={productModelLabel(value)}
                            description={profile === undefined
                              ? t("settings.modelFactsUnavailable")
                              : modelProfileCapabilityLabel(i18n, profile, { includeReasoning: false })}
                            {...(metadata === undefined ? {} : { metadata })}
                            disabled={busy || configuration === undefined}
                            onChange={(value) => {
                              configurationEdited.current = true;
                              invalidateProviderCheck();
                              setModel(value);
                            }}
                          />
                        );
                      })}
                    </div>
                    <SettingLabel label={t("settings.customModelId")}>
                      <input
                        value={model}
                        onChange={(event) => {
                          configurationEdited.current = true;
                          invalidateProviderCheck();
                          setModel(event.target.value);
                        }}
                        list={`product-models-${provider}`}
                        maxLength={256}
                        pattern="[A-Za-z0-9][A-Za-z0-9._:/-]*"
                        autoComplete="off"
                        spellCheck={false}
                        className="h-9 rounded-md border bg-[var(--input)] px-2 font-mono text-xs"
                      />
                      <datalist id={`product-models-${provider}`}>
                        {productModels(provider, modelCatalog, model).map((value) => (
                          <option key={value} value={value} />
                        ))}
                      </datalist>
                    </SettingLabel>
                    <p className={MODEL_HELP_CLASS}>{t("settings.modelHelp")}</p>
                  </fieldset>
                  {provider === "deepseek" && <fieldset
                    className="m-0 min-w-0 grid gap-2 border-0 p-0 disabled:opacity-60"
                    disabled={busy || configuration === undefined}
                  >
                    <legend className="mb-1 text-xs text-[var(--muted-foreground)]">{t("settings.reasoning")}</legend>
                    <div className="grid grid-cols-2 gap-2 sm:grid-cols-5">
                      {(["auto", "off", "low", "high", "max"] as const).map((value) => (
                        <label
                          key={value}
                          className="flex cursor-pointer items-center gap-2 rounded-lg border bg-[var(--card)] px-3 py-2 text-xs transition-colors has-[:checked]:border-[var(--primary)] has-[:checked]:bg-[var(--primary)]/8 has-[:disabled]:cursor-not-allowed has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-[var(--ring)]"
                        >
                          <input
                            type="radio"
                            name="reasoning-effort"
                            value={value}
                            checked={effort === value}
                            disabled={busy || configuration === undefined}
                            onChange={() => {
                              configurationEdited.current = true;
                              invalidateProviderCheck();
                              setEffort(value);
                            }}
                            className="size-3.5 accent-[var(--primary)]"
                          />
                          {reasoningEffortLabel(i18n, value)}
                        </label>
                      ))}
                    </div>
                    <p className={MODEL_HELP_CLASS}>{t("settings.reasoningHelp")}</p>
                  </fieldset>}
                  {configurationRestartBlocked && configuration !== undefined && (
                    <p className="m-0 flex items-start gap-2 rounded-lg border border-[var(--warning)]/30 bg-[var(--warning)]/7 p-3 text-xs leading-5 text-[var(--foreground)]" role="status">
                      <CircleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-[var(--warning)]" />
                      {t("settings.restartBlocked")}
                    </p>
                  )}
                </div>
                {configuration !== undefined && configurationStatus}
                {configuration !== undefined && (
                  <div
                    className="sticky bottom-0 z-10 -mx-5 mt-4 flex justify-end gap-2 border-t bg-[var(--popover)] px-5 py-3"
                    data-settings-actions
                  >
                    {credentialConfigured && (
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={busy || selectedConnection?.credentialSource === "environment"}
                        title={selectedConnection?.credentialSource === "environment"
                          ? t("settings.environmentCredential") : undefined}
                        onClick={() => setRemoveConfirmationOpen(true)}
                      >
                        <Trash2 className="size-3.5" /> {t("settings.removeKey")}
                      </Button>
                    )}
                    <Button variant="primary" size="sm" disabled={busy || !canSaveConfiguration} onClick={() => void save()}>
                      {t(configurationRestartBlocked ? "settings.saveDeferred" : "settings.saveReconnect")}
                    </Button>
                  </div>
                )}
              </section>
              {section === "access" && (
                <DeferredSettingsAccessSection
                  {...(grants === undefined ? {} : { grants })}
                  grantStatus={grantStatus}
                  {...(revokingGrant === undefined ? {} : { revokingGrant })}
                  onRevoke={revokeGrant}
                  onRetry={retryGrants}
                />
              )}
              {platform.host === "desktop" && section === "updates" && (
                <DeferredSettingsUpdateSection
                  {...(appVersion === undefined ? {} : { appVersion })}
                  state={updateState}
                  restartBlocked={configurationRestartBlocked}
                  onCheck={checkForUpdate}
                  onInstall={() => setUpdateConfirmationOpen(true)}
                />
              )}
        </div>
      </div>
      </Dialog>
      <ConfirmationDialog
        open={removeConfirmationOpen}
        onOpenChange={setRemoveConfirmationOpen}
        title={t("settings.removeTitle")}
        description={t("settings.removeConfirm", { provider: providerName })}
        closeLabel={t("dialog.close")}
        cancelLabel={t("dialog.cancel")}
        confirmLabel={t("settings.removeKey")}
        busy={busy}
        destructive
        icon={<Trash2 className="size-4" />}
        onConfirm={() => void remove()}
      />
      <ConfirmationDialog
        open={updateConfirmationOpen}
        onOpenChange={setUpdateConfirmationOpen}
        title={t("settings.updateConfirmTitle")}
        description={t("settings.updateConfirmDescription")}
        closeLabel={t("dialog.close")}
        cancelLabel={t("dialog.cancel")}
        confirmLabel={t("settings.updateInstall")}
        busy={updateState.phase === "installing"}
        icon={<Download className="size-4" />}
        onConfirm={() => void installUpdate()}
      />
    </>
  );
}

function runtimeProductProfile(
  host: ProductHostView,
  requestedProvider?: ProductProvider,
): Pick<ProductConfigurationView, "provider" | "model" | "reasoningEffort" | "baseUrl"> | undefined {
  const profile = requestedProvider === undefined
    ? { provider: host.provider, model: host.model, reasoningEffort: host.reasoningEffort }
    : host.modelProfiles.find((candidate) => candidate.provider === requestedProvider)
      ?? (host.provider === requestedProvider
        ? { provider: host.provider, model: host.model, reasoningEffort: host.reasoningEffort }
        : undefined);
  if (profile === undefined) return undefined;
  const provider = profile.provider.toLowerCase();
  if (!host.available || (provider !== "deepseek" && provider !== "openai"
    && provider !== "openai-compatible" && provider !== "zhipu")) {
    return undefined;
  }
  if (!isProductModelId(profile.model)) return undefined;
  const reasoningEffort = profile.reasoningEffort;
  if (provider === "deepseek" && !isDeepSeekReasoningEffort(reasoningEffort)) return undefined;
  return {
    provider,
    model: profile.model as ProductModel,
    reasoningEffort: provider === "deepseek" ? reasoningEffort as DeepSeekReasoningEffort : "",
    baseUrl: "",
  };
}

function productModels(
  provider: ProductProvider,
  catalog?: ProductModelCatalogView,
  selected?: ProductModel,
): readonly ProductModel[] {
  const builtin: readonly ProductModel[] = provider === "openai"
    ? OPENAI_PRODUCT_MODELS
    : provider === "openai-compatible" ? []
    : provider === "zhipu" ? ZHIPU_PRODUCT_MODELS : DEEPSEEK_PRODUCT_MODELS;
  const models = catalog?.provider === provider ? catalog.models : builtin;
  return selected !== undefined && selected.length > 0 && !models.includes(selected)
    ? [selected, ...models]
    : models;
}

function productConfigurationInput(
  provider: ProductProvider,
  model: ProductModel,
  effort: DeepSeekReasoningEffort,
  apiKey: string,
  baseUrl: string,
): ProductConfigurationInput {
  const fields = { model, apiKey: apiKey.trim() };
  if (provider === "deepseek") return { ...fields, provider, reasoningEffort: effort };
  if (provider === "openai-compatible") return { ...fields, provider, reasoningEffort: "", baseUrl: baseUrl.trim() };
  return { ...fields, provider, reasoningEffort: "" };
}

function isCompatibleBaseUrl(value: string): boolean {
  if (value.length === 0 || value.length > 2_048) return false;
  try {
    const url = new URL(value);
    return url.protocol === "https:" && url.username.length === 0 && url.password.length === 0
      && url.search.length === 0 && url.hash.length === 0;
  } catch {
    return false;
  }
}

function isProductModelId(value: string): boolean {
  return value.length > 0 && value.length <= 256 && /^[A-Za-z0-9][A-Za-z0-9._:/-]*$/u.test(value);
}

function isDeepSeekReasoningEffort(value: string): value is DeepSeekReasoningEffort {
  return value === "auto" || value === "off" || value === "low"
    || value === "high" || value === "max";
}

function publishedModelProfile(
  host: ProductHostView,
  provider: ProductProvider,
  model: ProductModel,
  effort: DeepSeekReasoningEffort,
) {
  return host.modelProfiles.find((profile) => profile.provider === provider
    && profile.model === model && (provider !== "deepseek" || profile.reasoningEffort === effort))
    ?? host.modelProfiles.find((profile) => profile.provider === provider && profile.model === model);
}

function SettingsNavButton({
  active,
  icon,
  label,
  onClick,
}: {
  readonly active: boolean;
  readonly icon: ReactNode;
  readonly label: string;
  readonly onClick: () => void;
}) {
  return (
    <button
      type="button"
      className={cx(
        "flex shrink-0 items-center gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium outline-none transition-colors hover:bg-[var(--accent)] focus-visible:ring-2 focus-visible:ring-[var(--ring)] [&>svg]:size-3.5",
        active && "bg-[var(--surface-raised)] text-[var(--foreground)] shadow-sm",
        !active && "text-[var(--muted-foreground)]",
      )}
      aria-current={active ? "page" : undefined}
      onClick={onClick}
    >
      {icon}
      {label}
    </button>
  );
}

type ConfigurationStatusTone = "neutral" | "success" | "warning" | "error" | "progress";

type ProviderCheckState =
  | { readonly phase: "idle" }
  | { readonly phase: "checking" }
  | { readonly phase: "result"; readonly result: ProviderStatusResult }
  | { readonly phase: "error" };

function ProviderConnectionCard({
  state,
  model,
  i18n,
  draftPending,
  disabled,
  disabledReason,
  onCheck,
}: {
  readonly state: ProviderCheckState;
  readonly model: string;
  readonly i18n: ReturnType<typeof useSettingsI18n>;
  readonly draftPending: boolean;
  readonly disabled: boolean;
  readonly disabledReason?: string;
  readonly onCheck: () => void;
}) {
  const { t } = i18n;
  const presentation = providerCheckPresentation(state, i18n, draftPending);
  return (
    <section
      className={`mb-3 rounded-lg border p-3 ${configurationStatusClass(presentation.tone)}`}
      aria-labelledby="provider-connection-title"
      data-provider-connection-status={presentation.status}
    >
      <div className="flex items-start gap-3">
        <span className="mt-0.5 grid size-7 shrink-0 place-items-center rounded-full border bg-[var(--background)]">
          {state.phase === "checking"
            ? <LoaderCircle aria-hidden="true" className="size-3.5 animate-spin text-[var(--primary)]" />
            : <Wifi aria-hidden="true" className="size-3.5" />}
        </span>
        <span className="min-w-0 flex-1">
          <span className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
            <span id="provider-connection-title" className="text-xs font-medium">
              {t(draftPending ? "settings.connection.draft" : "settings.connection.current")}
            </span>
            <span className="text-xs font-medium text-[var(--muted-foreground)]">
              {productModelLabel(model)}
            </span>
          </span>
          <span className="mt-1 block text-xs font-medium">{presentation.label}</span>
          <span className="mt-0.5 block text-xs leading-4 text-[var(--muted-foreground)]">
            {presentation.detail}
          </span>
          {disabledReason !== undefined && (
            <span
              className="mt-1 block text-xs leading-4 text-[var(--warning)]"
              data-provider-check-blocked
            >
              {disabledReason}
            </span>
          )}
          {state.phase === "result" && (
            <time
              dateTime={state.result.checkedAt}
              title={new Intl.DateTimeFormat(i18n.locale, {
                dateStyle: "medium",
                timeStyle: "medium",
              }).format(new Date(state.result.checkedAt))}
              className="mt-1 block text-xs text-[var(--muted-foreground)]"
            >
              {t("settings.connection.checkedNow")}
            </time>
          )}
        </span>
        <Button
          variant="secondary"
          size="sm"
          disabled={disabled || state.phase === "checking"}
          onClick={onCheck}
        >
          {state.phase === "checking"
            ? t("settings.connection.checking")
            : t("settings.connection.check")}
        </Button>
      </div>
    </section>
  );
}

function providerCheckPresentation(
  state: ProviderCheckState,
  i18n: ReturnType<typeof useSettingsI18n>,
  draftPending: boolean,
): {
  readonly status: ProviderConnectionStatus | "IDLE" | "CHECKING" | "ERROR";
  readonly tone: ConfigurationStatusTone;
  readonly label: string;
  readonly detail: string;
} {
  const { t } = i18n;
  if (state.phase === "idle") return {
    status: "IDLE",
    tone: "neutral",
    label: t("settings.connection.unchecked"),
    detail: t("settings.connection.zeroToken"),
  };
  if (state.phase === "checking") return {
    status: "CHECKING",
    tone: "progress",
    label: t("settings.connection.checking"),
    detail: t("settings.connection.zeroToken"),
  };
  if (state.phase === "error") return {
    status: "ERROR",
    tone: "error",
    label: t("settings.connection.failed"),
    detail: t("settings.connection.failedDetail"),
  };
  switch (state.result.status) {
    case "READY": return {
      status: state.result.status,
      tone: "success",
      label: t(draftPending ? "settings.connection.readyDraft" : "settings.connection.ready"),
      detail: t(state.result.provider === "zhipu"
        ? "settings.connection.readyCredentialDetail"
        : draftPending ? "settings.connection.readyDraftDetail" : "settings.connection.readyDetail"),
    };
    case "UNAUTHENTICATED": return {
      status: state.result.status,
      tone: "error",
      label: t("settings.connection.unauthenticated"),
      detail: t("settings.connection.unauthenticatedDetail"),
    };
    case "PERMISSION_DENIED": return {
      status: state.result.status,
      tone: "warning",
      label: t("settings.connection.permissionDenied"),
      detail: t("settings.connection.permissionDeniedDetail"),
    };
    case "MODEL_UNAVAILABLE": return {
      status: state.result.status,
      tone: "warning",
      label: t("settings.connection.modelUnavailable"),
      detail: t("settings.connection.modelUnavailableDetail"),
    };
    case "PROVIDER_UNAVAILABLE": return {
      status: state.result.status,
      tone: "warning",
      label: t("settings.connection.providerUnavailable"),
      detail: t("settings.connection.providerUnavailableDetail"),
    };
    case "UNREACHABLE": return {
      status: state.result.status,
      tone: "error",
      label: t("settings.connection.unreachable"),
      detail: t("settings.connection.unreachableDetail"),
    };
    case "INVALID_RESPONSE": return {
      status: state.result.status,
      tone: "error",
      label: t("settings.connection.invalidResponse"),
      detail: t("settings.connection.invalidResponseDetail"),
    };
  }
}

function ConfigurationStatusIcon({
  tone,
}: {
  readonly tone: ConfigurationStatusTone;
}) {
  const className = "mt-0.5 size-3.5 shrink-0";
  if (tone === "success") return <ShieldCheck className={`${className} text-[var(--success)]`} />;
  if (tone === "error") return <CircleAlert className={`${className} text-[var(--danger)]`} />;
  if (tone === "progress") return <LoaderCircle className={`${className} animate-spin text-[var(--primary)]`} />;
  if (tone === "warning") return <KeyRound className={`${className} text-[var(--warning)]`} />;
  return <KeyRound className={`${className} text-[var(--muted-foreground)]`} />;
}

function configurationStatusClass(tone: ConfigurationStatusTone): string {
  if (tone === "success") return "border-[var(--success)]/25 bg-[var(--success)]/5 text-[var(--foreground)]";
  if (tone === "error") return "border-[var(--danger)]/30 bg-[var(--danger)]/5 text-[var(--foreground)]";
  if (tone === "progress") return "border-[var(--primary)]/25 bg-[var(--primary)]/5 text-[var(--foreground)]";
  if (tone === "warning") return "border-[var(--warning)]/25 bg-[var(--warning)]/5 text-[var(--foreground)]";
  return "bg-[var(--card)] text-[var(--muted-foreground)]";
}

function ModelChoice({
  value,
  selected,
  title,
  description,
  metadata,
  disabled,
  onChange,
}: {
  readonly value: ProductModel;
  readonly selected: boolean;
  readonly title: string;
  readonly description: string;
  readonly metadata?: string;
  readonly disabled: boolean;
  readonly onChange: (value: ProductModel) => void;
}) {
  return (
    <label className="relative grid min-w-0 cursor-pointer gap-2 rounded-xl border bg-[var(--card)] p-3 transition-colors has-[:checked]:border-[var(--primary)] has-[:checked]:bg-[var(--primary)]/8 has-[:disabled]:cursor-not-allowed has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-[var(--ring)]">
      <input
        type="radio"
        name="product-model"
        value={value}
        checked={selected}
        disabled={disabled}
        onChange={() => onChange(value)}
        className="sr-only"
      />
      <span className="flex items-start justify-between gap-2">
        <span className="flex min-w-0 items-center gap-2 text-xs font-semibold text-[var(--foreground)]">
          <span className="text-[var(--primary)]" aria-hidden="true"><Cpu className="size-4" /></span>
          {title}
        </span>
      </span>
      <span className="text-xs leading-4 text-[var(--muted-foreground)]">{description}</span>
      {metadata !== undefined ? (
        <span className="text-xs leading-4 text-[var(--muted-foreground)]">{metadata}</span>
      ) : null}
    </label>
  );
}

function SettingLabel({
  label,
  className = "",
  children,
}: {
  readonly label: string;
  readonly className?: string;
  readonly children: ReactNode;
}) {
  return (
    <label className={`grid gap-1.5 text-xs text-[var(--muted-foreground)] ${className}`}>
      <span>{label}</span>
      {children}
    </label>
  );
}

function SettingsSectionFallback() {
  return <div className="h-32 animate-pulse rounded-xl bg-[var(--secondary)]" aria-busy="true" />;
}
