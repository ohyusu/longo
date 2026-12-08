import {
  onboardingCopy,
  onboardingProfileSummary,
  onboardingReason,
  resolveOnboardingLocale,
} from "./i18n.js";

const bridge = window.longoOnboarding;
const intro = document.querySelector("#setup-intro");
const form = document.querySelector("#setup-form");
const providerChoices = [...document.querySelectorAll('input[name="provider"]')];
const modelChoices = [...document.querySelectorAll('input[name="model"]')];
const CUSTOM_MODEL = "__custom__";
const customModel = document.querySelector("#custom-model");
const customModelField = document.querySelector("#custom-model-field");
const providerModels = document.querySelector("#provider-models");
const loadModels = document.querySelector("#load-models");
const modelDirectoryStatus = document.querySelector("#model-directory-status");
const effortChoices = [...document.querySelectorAll('input[name="effort"]')];
const apiKey = document.querySelector("#api-key");
const baseUrl = document.querySelector("#base-url");
const baseUrlField = document.querySelector("#base-url-field");
const status = document.querySelector("#status");
const save = document.querySelector("#save");
const cancel = document.querySelector("#cancel");
const retryLoad = document.querySelector("#retry-load");
const continueOffline = document.querySelector("#continue-offline");
const reveal = document.querySelector("#reveal");
const getKey = document.querySelector("#get-key");
const language = document.querySelector("#language");
const apiKeyLabel = document.querySelector("#api-key-label");
const reasoningSettings = document.querySelector("#reasoning-settings");
const advancedSettingsSummary = document.querySelector("#advanced-settings-summary");
let locale = resolveOnboardingLocale(navigator.language);
let statusState = { kind: "copy", value: "loading" };
let credentialConfigured = false;
let configuredCredentialAvailable = false;
let configuredProvider;
let hydrationInFlight = false;
let userClaimedInput = false;
let pendingFocusTarget;
let configurationDisabled = true;
let modelDirectoryRequest = 0;
let modelDirectoryBusy = false;
let modelDirectoryStatusKey = "";

if (!bridge || typeof bridge.continueOffline !== "function"
  || !(intro instanceof HTMLElement)
  || !(form instanceof HTMLFormElement)
  || !(customModel instanceof HTMLInputElement)
  || !(customModelField instanceof HTMLElement)
  || !(providerModels instanceof HTMLDataListElement)
  || !(loadModels instanceof HTMLButtonElement)
  || !(modelDirectoryStatus instanceof HTMLElement)
  || providerChoices.length === 0
  || modelChoices.length === 0
  || effortChoices.length === 0
  || modelChoices.some((choice) => !(choice instanceof HTMLInputElement))
  || effortChoices.some((choice) => !(choice instanceof HTMLInputElement))
  || providerChoices.some((choice) => !(choice instanceof HTMLInputElement))
  || !(apiKey instanceof HTMLInputElement)
  || !(baseUrl instanceof HTMLInputElement)
  || !(baseUrlField instanceof HTMLElement)
  || !(status instanceof HTMLElement)
  || !(save instanceof HTMLButtonElement)
  || !(cancel instanceof HTMLButtonElement)
  || !(retryLoad instanceof HTMLButtonElement)
  || !(continueOffline instanceof HTMLButtonElement)
  || !(reveal instanceof HTMLButtonElement)
  || !(getKey instanceof HTMLButtonElement)
  || !(language instanceof HTMLButtonElement)) {
  document.documentElement.lang = locale;
  document.body.textContent = onboardingCopy(locale, "bridgeUnavailable");
  throw new Error("Onboarding bridge is unavailable");
}

if (!(advancedSettingsSummary instanceof HTMLElement)) {
  document.documentElement.lang = locale;
  document.body.textContent = onboardingCopy(locale, "bridgeUnavailable");
  throw new Error("Onboarding summary is unavailable");
}

if (bridge.platform === "win32") {
  intro.dataset.i18n = "introWindows";
  apiKey.setAttribute("aria-describedby", "setup-intro key-help");
}

const statusText = () => statusState.kind === "copy"
  ? onboardingCopy(locale, statusState.value)
  : statusState.kind === "reason"
    ? onboardingReason(locale, statusState.value)
    : "";

const statusTone = () => {
  if (statusState.kind === "reason") return [
    "desktop.providerUnavailable",
    "desktop.providerUnreachable",
  ].includes(statusState.value) ? "warning" : "error";
  if (statusState.kind !== "copy") return "neutral";
  if (statusState.value === "credentialConfigured") return "success";
  if (["loading", "saving"].includes(statusState.value)) return "progress";
  if (["loadFailed", "saveFailed", "providerSiteFailed", "continueOfflineFailed"].includes(statusState.value)) {
    return "error";
  }
  return "warning";
};

const renderStatus = () => {
  status.textContent = statusText();
  status.dataset.tone = statusTone();
};

const applyLocale = () => {
  document.documentElement.lang = locale;
  document.title = onboardingCopy(locale, "windowTitle");
  for (const element of document.querySelectorAll("[data-i18n]")) {
    const key = element.getAttribute("data-i18n");
    if (key !== null) element.textContent = onboardingCopy(locale, key);
  }
  language.textContent = onboardingCopy(locale, "switchLabel");
  language.setAttribute("aria-label", onboardingCopy(locale, "switchLanguage"));
  reveal.textContent = onboardingCopy(locale, apiKey.type === "text" ? "hide" : "show");
  apiKey.placeholder = onboardingCopy(
    locale,
    credentialConfigured ? "keyPlaceholderKeep" : "keyPlaceholderEnter",
  );
  const provider = selectedChoice(providerChoices) ?? "deepseek";
  apiKeyLabel.textContent = onboardingCopy(locale, provider === "openai"
    ? "apiKeyOpenAi"
    : provider === "openai-compatible" ? "apiKeyOpenAiCompatible"
      : provider === "zhipu" ? "apiKeyZhipu" : "apiKeyDeepSeek");
  getKey.textContent = onboardingCopy(locale, provider === "openai"
    ? "getKeyOpenAi"
    : provider === "zhipu" ? "getKeyZhipu" : "getKeyDeepSeek");
  getKey.hidden = provider === "openai-compatible";
  updateAdvancedSettingsSummary();
  renderModelDirectory();
  renderStatus();
};

const setStatusCopy = (key) => {
  statusState = { kind: "copy", value: key };
  renderStatus();
};

const setStatusReason = (reason) => {
  statusState = { kind: "reason", value: reason };
  renderStatus();
};

const setBusy = (busy) => {
  setConfigurationControlsDisabled(busy);
  cancel.disabled = busy;
  retryLoad.disabled = busy;
  continueOffline.disabled = busy;
  language.disabled = busy;
};

const setConfigurationControlsDisabled = (disabled) => {
  configurationDisabled = disabled;
  save.disabled = disabled;
  for (const choice of [...providerChoices, ...effortChoices]) choice.disabled = disabled;
  for (const choice of modelChoices) {
    const card = choice.closest("[data-provider-model]");
    choice.disabled = disabled || (card instanceof HTMLElement && card.hidden);
  }
  apiKey.disabled = disabled;
  baseUrl.disabled = disabled || baseUrlField.hidden;
  reveal.disabled = disabled;
  getKey.disabled = disabled;
  updateCustomModelControl();
};

const deliverPendingFocus = () => {
  if (!(pendingFocusTarget instanceof HTMLElement)) return;
  if (userClaimedInput && document.activeElement !== retryLoad) {
    pendingFocusTarget = undefined;
    return;
  }
  if (pendingFocusTarget.hidden || pendingFocusTarget.matches(":disabled")) return;
  const target = pendingFocusTarget;
  target.focus({ preventScroll: true });
  if (document.activeElement === target) pendingFocusTarget = undefined;
};

const focusIfUnowned = (target) => {
  if (!userClaimedInput || document.activeElement === retryLoad) {
    pendingFocusTarget = target;
    deliverPendingFocus();
  }
};

const claimInput = () => {
  userClaimedInput = true;
  pendingFocusTarget = undefined;
};

const selectChoice = (choices, value) => {
  const choice = choices.find((candidate) => candidate.value === value);
  if (choice !== undefined) choice.checked = true;
};

const selectedChoice = (choices) => choices.find((choice) => choice.checked)?.value;
const selectedModel = () => selectedChoice(modelChoices) === CUSTOM_MODEL
  ? customModel.value.trim() : selectedChoice(modelChoices);

const renderModelDirectory = () => {
  loadModels.hidden = selectedChoice(providerChoices) !== "openai-compatible"
    || typeof bridge.listModels !== "function";
  loadModels.disabled = configurationDisabled || modelDirectoryBusy
    || baseUrl.value.trim().length === 0 || (apiKey.value.length === 0 && !credentialConfigured);
  loadModels.textContent = onboardingCopy(locale, modelDirectoryBusy ? "modelDirectoryLoading" : "modelDirectoryLoad");
  modelDirectoryStatus.textContent = modelDirectoryStatusKey.length === 0
    ? "" : onboardingCopy(locale, modelDirectoryStatusKey);
};

const invalidateModelDirectory = () => {
  modelDirectoryRequest += 1;
  modelDirectoryBusy = false;
  modelDirectoryStatusKey = "";
  providerModels.replaceChildren();
  renderModelDirectory();
};

const updateCustomModelControl = () => {
  const custom = selectedChoice(modelChoices) === CUSTOM_MODEL;
  customModelField.hidden = !custom;
  customModel.disabled = configurationDisabled || !custom;
  customModel.required = custom;
  if (custom) customModel.closest("details").open = true;
  renderModelDirectory();
};

const updateAdvancedSettingsSummary = () => {
  const provider = selectedChoice(providerChoices) ?? "deepseek";
  advancedSettingsSummary.textContent = onboardingProfileSummary(
    locale,
    selectedModel() || (provider === "openai-compatible" ? onboardingCopy(locale, "modelId")
      : provider === "openai"
      ? "gpt-5.6-terra"
      : provider === "zhipu" ? "glm-5.2" : "deepseek-flash"),
    provider === "deepseek" ? selectedChoice(effortChoices) ?? "auto" : "",
  );
};

const applyProvider = (provider, preserveModel = false) => {
  invalidateModelDirectory();
  const modelProvider = provider;
  for (const card of document.querySelectorAll("[data-provider-model]")) {
    const visible = card.getAttribute("data-provider-model") === modelProvider;
    card.hidden = !visible;
    const choice = card.querySelector('input[name="model"]');
    if (choice instanceof HTMLInputElement) choice.disabled = !visible;
  }
  reasoningSettings.hidden = provider !== "deepseek";
  baseUrlField.hidden = provider !== "openai-compatible";
  baseUrl.required = provider === "openai-compatible";
  baseUrl.disabled = provider !== "openai-compatible";
  if (!preserveModel || !modelChoices.some((choice) => choice.checked && !choice.disabled)) {
    customModel.value = "";
    selectChoice(modelChoices, provider === "openai-compatible" ? CUSTOM_MODEL
      : provider === "openai" ? "gpt-5.6-terra"
      : provider === "zhipu" ? "glm-5.2" : "deepseek-flash");
  }
  credentialConfigured = configuredProvider === provider && configuredCredentialAvailable;
  apiKey.required = !credentialConfigured;
  apiKey.value = "";
  if (configuredProvider !== undefined) {
    statusState = { kind: "copy", value: credentialConfigured ? "credentialConfigured" : "credentialMissing" };
  }
  updateCustomModelControl();
  applyLocale();
};

setConfigurationControlsDisabled(true);
window.addEventListener("focus", deliverPendingFocus);
document.addEventListener("keydown", claimInput, { capture: true });
document.addEventListener("pointerdown", claimInput, { capture: true });
applyLocale();

const hydrateConfiguration = async () => {
  if (hydrationInFlight) return;
  hydrationInFlight = true;
  form.setAttribute("aria-busy", "true");
  retryLoad.hidden = true;
  retryLoad.disabled = true;
  setConfigurationControlsDisabled(true);
  setStatusCopy("loading");
  try {
    const result = await bridge.load();
    form.setAttribute("aria-busy", "false");
    if (!result.supported) {
      setStatusReason(result.reason);
      retryLoad.hidden = false;
      retryLoad.disabled = false;
      focusIfUnowned(retryLoad);
      return;
    }
    if (result.value !== null) {
      configuredProvider = result.value.provider;
      credentialConfigured = result.value.credentialConfigured;
      configuredCredentialAvailable = result.value.credentialConfigured;
      selectChoice(providerChoices, result.value.provider);
      applyProvider(result.value.provider, true);
      baseUrl.value = result.value.baseUrl ?? "";
      const recommended = modelChoices.some((choice) => choice.value === result.value.model
        && choice.closest("[data-provider-model]")?.getAttribute("data-provider-model") === result.value.provider);
      selectChoice(modelChoices, recommended ? result.value.model : CUSTOM_MODEL);
      customModel.value = recommended ? "" : result.value.model;
      selectChoice(effortChoices, result.value.reasoningEffort);
      apiKey.required = !result.value.credentialConfigured;
      setStatusCopy(result.value.credentialConfigured
        ? "credentialConfigured"
        : "credentialMissing");
    } else {
      credentialConfigured = false;
      apiKey.required = true;
      setStatusCopy("credentialMissing");
    }
    setConfigurationControlsDisabled(false);
    applyLocale();
    focusIfUnowned(credentialConfigured ? save : apiKey);
  } catch {
    form.setAttribute("aria-busy", "false");
    setStatusCopy("loadFailed");
    retryLoad.hidden = false;
    retryLoad.disabled = false;
    focusIfUnowned(retryLoad);
  } finally {
    hydrationInFlight = false;
    retryLoad.disabled = false;
  }
};

void hydrateConfiguration();

language.addEventListener("click", () => {
  locale = locale === "zh-CN" ? "en-US" : "zh-CN";
  applyLocale();
});

for (const choice of providerChoices) {
  choice.addEventListener("change", () => applyProvider(choice.value));
}

for (const choice of [...modelChoices, ...effortChoices]) {
  choice.addEventListener("change", () => {
    updateCustomModelControl();
    updateAdvancedSettingsSummary();
  });
}
customModel.addEventListener("input", updateAdvancedSettingsSummary);
baseUrl.addEventListener("input", invalidateModelDirectory);
apiKey.addEventListener("input", invalidateModelDirectory);

loadModels.addEventListener("click", async () => {
  if (loadModels.disabled || selectedChoice(providerChoices) !== "openai-compatible") return;
  const requestId = ++modelDirectoryRequest;
  const input = { provider: "openai-compatible", apiKey: apiKey.value,
    baseUrl: baseUrl.value.trim(), forceRefresh: true };
  const ownsRequest = () => requestId === modelDirectoryRequest
    && selectedChoice(providerChoices) === input.provider
    && baseUrl.value.trim() === input.baseUrl && apiKey.value === input.apiKey;
  modelDirectoryBusy = true;
  modelDirectoryStatusKey = "modelDirectoryLoading";
  renderModelDirectory();
  try {
    const result = await bridge.listModels(input);
    if (!ownsRequest()) return;
    if (result.supported && result.value.provider === input.provider) {
      providerModels.replaceChildren(...result.value.models.map((model) => new Option(model, model)));
      modelDirectoryStatusKey = result.value.warning.length === 0 && result.value.models.length > 0
        ? "modelDirectoryReady" : "modelDirectoryFailed";
    } else modelDirectoryStatusKey = "modelDirectoryFailed";
  } catch {
    if (ownsRequest()) modelDirectoryStatusKey = "modelDirectoryFailed";
  } finally {
    if (ownsRequest()) {
      modelDirectoryBusy = false;
      renderModelDirectory();
    }
  }
});

reveal.addEventListener("click", () => {
  apiKey.type = apiKey.type === "text" ? "password" : "text";
  reveal.textContent = onboardingCopy(locale, apiKey.type === "text" ? "hide" : "show");
});

getKey.addEventListener("click", () => {
  void bridge.openProviderSite(selectedChoice(providerChoices)).then((result) => {
    if (!result.supported) setStatusReason(result.reason);
  }).catch(() => setStatusCopy("providerSiteFailed"));
});

cancel.addEventListener("click", () => void bridge.cancel());

retryLoad.addEventListener("click", () => void hydrateConfiguration());

continueOffline.addEventListener("click", () => {
  setBusy(true);
  setStatusCopy("continuingOffline");
  void bridge.continueOffline().then((result) => {
    if (!result.supported) {
      setStatusReason(result.reason);
      setBusy(false);
    }
  }).catch(() => {
    setStatusCopy("continueOfflineFailed");
    setBusy(false);
  });
});

form.addEventListener("submit", (event) => {
  event.preventDefault();
  if (!form.reportValidity()) return;
  setBusy(true);
  continueOffline.hidden = true;
  setStatusCopy("saving");
  const secret = apiKey.value;
  const provider = selectedChoice(providerChoices);
  void bridge.save({
    provider,
    model: selectedModel(),
    reasoningEffort: provider === "deepseek" ? selectedChoice(effortChoices) : "",
    ...(provider === "openai-compatible" ? { baseUrl: baseUrl.value.trim() } : {}),
    apiKey: secret,
  }).then((result) => {
    if (!result.supported) {
      setStatusReason(result.reason);
      continueOffline.hidden = ![
        "desktop.providerUnavailable",
        "desktop.providerUnreachable",
      ].includes(result.reason);
      setBusy(false);
      apiKey.focus();
      return;
    }
    apiKey.value = "";
  }).catch(() => {
    setStatusCopy("saveFailed");
    setBusy(false);
    apiKey.focus();
  });
});
