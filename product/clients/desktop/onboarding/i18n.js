const messages = Object.freeze({
  eyebrow: { zh: "本地优先的智能编码工作台", en: "LOCAL-FIRST AGENT CODING WORKBENCH" },
  title: { zh: "连接模型服务", en: "Connect a model provider" },
  intro: {
    zh: "在这台设备上配置模型服务。之后可在设置或新任务中切换模型。",
    en: "Choose a provider and add an API key. You can switch models later in Settings or for a new task.",
  },
  introWindows: {
    zh: "你可以在这台 Windows 设备上使用计划模式读取和分析项目。默认审批策略下的编码任务，请在配有受支持命令沙箱的 macOS 或 Linux 上运行。",
    en: "Use Plan mode on this Windows device to read and analyze your project. To run coding tasks with the default approval policy, open Longo Code on macOS or Linux with a supported command sandbox.",
  },
  provider: { zh: "模型服务", en: "Provider" },
  providerOpenAiCompatible: { zh: "OpenAI 兼容", en: "OpenAI Compatible" },
  baseUrl: { zh: "API Base URL", en: "API Base URL" },
  baseUrlHelp: {
    zh: "填写兼容 OpenAI Responses API 的 HTTPS 地址；模型目录从该地址的 /models 获取。",
    en: "Enter the HTTPS endpoint compatible with the OpenAI Responses API. Models are discovered from /models.",
  },
  model: { zh: "模型", en: "Model" },
  modelCustom: { zh: "自定义模型", en: "Custom model" },
  modelCustomDescription: { zh: "填写模型服务提供的精确标识", en: "Use the exact ID provided by your model service" },
  modelId: { zh: "模型 ID", en: "Model ID" },
  modelIdHelp: { zh: "填写服务支持的模型 ID；模型建议不可用时仍可手动填写。", en: "Enter a model ID supported by your provider. You can type it even when suggestions are unavailable." },
  modelDirectoryLoad: { zh: "读取模型列表", en: "Load models" },
  modelDirectoryLoading: { zh: "正在读取模型列表…", en: "Loading models…" },
  modelDirectoryReady: { zh: "已读取模型建议；请选择一项或填写自己的模型 ID。", en: "Model suggestions are ready. Choose one or enter your model ID." },
  modelDirectoryFailed: { zh: "模型建议暂不可用，仍可手动填写模型 ID。", en: "Model suggestions are unavailable. You can still enter a model ID." },
  modelPro: { zh: "DeepSeek V4 Pro", en: "DeepSeek V4 Pro" },
  modelProTag: { zh: "复杂任务", en: "Complex tasks" },
  modelProDescription: { zh: "适合复杂架构、深度调试与高难任务", en: "Best for architecture, deep debugging, and difficult tasks" },
  modelFlash: { zh: "DeepSeek V4.1 Flash", en: "DeepSeek V4.1 Flash" },
  modelFlashTag: { zh: "推荐", en: "Recommended" },
  modelFlashDescription: { zh: "适合日常编码、快速迭代与频繁交互", en: "Best for everyday coding, rapid iteration, and frequent interaction" },
  modelV4Flash: { zh: "DeepSeek V4 Flash", en: "DeepSeek V4 Flash" },
  modelV4FlashTag: { zh: "兼容标识", en: "Retained identity" },
  modelV4FlashDescription: {
    zh: "保留 V4 标识；当前路由与 V4.1 Flash 一致",
    en: "Retained V4 identity; currently routed like V4.1 Flash",
  },
  modelOpenAiTerraDescription: { zh: "速度、能力与成本均衡，适合大多数编码任务", en: "Balanced speed, capability, and cost for most coding tasks" },
  modelOpenAiSolDescription: { zh: "能力优先，适合复杂架构、深度调试与高难任务", en: "Capability-first for architecture, deep debugging, and difficult tasks" },
  modelOpenAiLunaDescription: { zh: "低延迟与成本优先，适合轻量修改和高频交互", en: "Latency- and cost-first for lightweight edits and frequent interaction" },
  modelZhipuDescription: { zh: "最新旗舰模型，适合复杂编码、推理与智能体任务", en: "Latest flagship for complex coding, reasoning, and agent tasks" },
  modelZhipuFlashDescription: { zh: "适合日常编码、快速迭代与成本敏感任务", en: "Best for everyday coding, rapid iteration, and cost-sensitive tasks" },
  modelFastTag: { zh: "快速", en: "Fast" },
  modelHelp: { zh: "模型目录由本机服务发布，可随时在设置或新任务中切换。", en: "The local service publishes the model catalog. Switch models later in Settings or for a new task." },
  reasoning: { zh: "推理强度", en: "Reasoning" },
  reasoningAuto: { zh: "自动", en: "Auto" },
  reasoningOff: { zh: "关闭", en: "Off" },
  reasoningLow: { zh: "低", en: "Low" },
  reasoningMax: { zh: "最高", en: "Max" },
  reasoningHigh: { zh: "高", en: "High" },
  reasoningHelp: { zh: "自动由模型平衡速度与深度；仅在明确需要时手动调整。", en: "Auto lets the model balance speed and depth. Override it only when needed." },
  apiKeyDeepSeek: { zh: "DeepSeek API 密钥", en: "DeepSeek API key" },
  apiKeyOpenAi: { zh: "OpenAI API 密钥", en: "OpenAI API key" },
  apiKeyOpenAiCompatible: { zh: "兼容服务 API 密钥", en: "Compatible provider API key" },
  apiKeyZhipu: { zh: "智谱 API 密钥", en: "Zhipu API key" },
  getKeyDeepSeek: { zh: "获取 DeepSeek API 密钥 ↗", en: "Get a DeepSeek API key ↗" },
  getKeyOpenAi: { zh: "获取 OpenAI API 密钥 ↗", en: "Get an OpenAI API key ↗" },
  getKeyZhipu: { zh: "获取智谱 API 密钥 ↗", en: "Get a Zhipu API key ↗" },
  privacy: { zh: "密钥只保存在这台设备的受保护凭据存储中；不会进入项目、产品配置或任务记录。", en: "Your key stays in protected credential storage on this device. It never enters projects, product configuration, or task history." },
  advancedSettings: { zh: "模型与推理设置", en: "Model and reasoning settings" },
  show: { zh: "显示", en: "Show" },
  hide: { zh: "隐藏", en: "Hide" },
  keyHelp: {
    zh: "已有密钥时可留空；应用不会显示这台设备上安全保存的值。",
    en: "Leave this blank to keep an existing key. Longo never displays the securely stored value.",
  },
  keyPlaceholderEnter: { zh: "输入 sk-…", en: "Enter sk-…" },
  keyPlaceholderKeep: { zh: "留空以保留现有密钥", en: "Leave blank to keep the current key" },
  exit: { zh: "退出", en: "Quit" },
  continueOffline: { zh: "离线进入工作台", en: "Continue offline" },
  continuingOffline: { zh: "正在启动离线工作台；联网后可在设置中重新检查…", en: "Starting the offline workbench. Check again in Settings when connected…" },
  continueOfflineFailed: { zh: "无法进入离线工作台，请重试连接或重新启动应用。", en: "Could not open the offline workbench. Retry the connection or restart the app." },
  save: { zh: "保存并启动", en: "Save and start" },
  switchLanguage: { zh: "切换到英文", en: "Switch to Chinese" },
  switchLabel: { zh: "English", en: "简体中文" },
  windowTitle: { zh: "设置 Longo Code", en: "Set up Longo Code" },
  bridgeUnavailable: { zh: "安全设置组件不可用，请重新启动应用。", en: "Secure setup is unavailable. Restart the app." },
  credentialConfigured: { zh: "当前模型服务的密钥已安全保存在这台设备上；留空将保留它。", en: "This provider's key is stored securely on this device. Leave this blank to keep it." },
  credentialMissing: { zh: "尚未配置当前模型服务的密钥。", en: "A key has not been configured for this provider yet." },
  loading: { zh: "正在读取这台设备上的安全配置…", en: "Reading secure configuration from this device…" },
  loadFailed: { zh: "无法读取本机产品配置。", en: "The local product configuration could not be read." },
  retryLoad: { zh: "重新读取", en: "Retry" },
  saving: { zh: "正在安全保存，并由本机服务检查密钥与模型（不生成回复、不消耗 token）…", en: "Saving securely, then checking the key and model with the local service (no response generation or token use)…" },
  saveFailed: { zh: "安全配置未完成，请重试。", en: "Secure setup did not complete. Try again." },
  providerSiteFailed: { zh: "无法打开模型服务的密钥页面。", en: "The provider's API key page could not be opened." },
  unknownReason: { zh: "本机配置操作未完成。", en: "The local configuration action did not complete." },
  "reason.desktop.productLauncherMissing": { zh: "此版本无法在应用内修改模型或凭据。", en: "This build cannot change models or credentials inside the app." },
  "reason.desktop.credentialStoreUnavailable": { zh: "这台设备无法使用安全存储，因此不会保存 API 密钥。", en: "Secure storage is unavailable on this device, so the API key will not be saved." },
  "reason.desktop.credentialStoreTimedOut": { zh: "系统安全存储未及时响应。请完成可能出现的系统确认后重试。", en: "Secure system storage did not respond in time. Complete any system confirmation, then try again." },
  "reason.desktop.productConfigReadFailed": { zh: "无法读取本机产品配置。", en: "The local product configuration could not be read." },
  "reason.desktop.productConfigUnsupported": { zh: "本机配置包含当前桌面版不支持的选项。", en: "The local configuration contains options this desktop version does not support." },
  "reason.desktop.productConfigSecureReadFailed": { zh: "无法安全读取本机产品配置。", en: "The local product configuration could not be read securely." },
  "reason.desktop.productConfigInvalid": { zh: "模型服务、模型、推理强度或凭据格式无效。", en: "The provider, model, reasoning effort, or credential format is invalid." },
  "reason.desktop.credentialMissing": { zh: "这台设备上没有当前模型服务可用的密钥。", en: "No usable key for this provider is saved on this device." },
  "reason.desktop.productConfigSaveFailed": { zh: "无法安全保存本机产品配置。", en: "The local product configuration could not be saved securely." },
  "reason.desktop.productConfigSaveUnknown": { zh: "尚未确认当前模型配置。已写入的新密钥会保留；请先检查已保存的配置，再决定后续操作。", en: "The current model configuration could not be confirmed. Any newly saved API key has been retained. Check the saved configuration before deciding what to do next." },
  "reason.desktop.providerUnauthenticated": { zh: "模型服务拒绝了这个 API 密钥。请替换后重试。", en: "The model provider rejected this API key. Replace it and try again." },
  "reason.desktop.providerPermissionDenied": { zh: "密钥未被判定为无效，但当前项目、端点或模型权限不足。", en: "The key was not classified as invalid, but the current project, endpoint, or model permission is insufficient." },
  "reason.desktop.providerModelUnavailable": { zh: "这个密钥当前无法使用所选模型。请选择另一模型后重试。", en: "This key cannot use the selected model. Choose another model and try again." },
  "reason.desktop.providerUnavailable": { zh: "模型服务暂时不可用；密钥未被判定为无效，请稍后重试。", en: "The model provider is temporarily unavailable. The key was not classified as invalid; try again later." },
  "reason.desktop.providerUnreachable": { zh: "无法连接模型服务。请检查网络后重试。", en: "Could not reach the model provider. Check the network and try again." },
  "reason.desktop.providerCheckInvalid": { zh: "模型服务的连接检查响应未通过安全校验，请稍后重试。", en: "The provider connection-check response failed validation. Try again later." },
  "reason.desktop.providerCheckFailed": { zh: "本机服务未能完成连接检查，请重试。", en: "The local service could not complete the connection check. Try again." },
  "reason.desktop.providerOfflineContinuationUnavailable": { zh: "当前连接结果不允许离线继续，请重新检查配置。", en: "The current connection result does not allow offline continuation. Check the configuration again." },
  "reason.desktop.invalidProductSource": { zh: "已拒绝来自非产品窗口的配置操作。", en: "A configuration action from an untrusted window was rejected." },
  "reason.desktop.invalidOnboardingSource": { zh: "已拒绝来自非设置窗口的操作。", en: "An action from an untrusted setup window was rejected." },
});

export function resolveOnboardingLocale(systemLocale) {
  return String(systemLocale).toLowerCase().startsWith("zh") ? "zh-CN" : "en-US";
}

export function onboardingCopy(locale, key) {
  const message = messages[key];
  if (message === undefined) return key;
  return locale === "zh-CN" ? message.zh : message.en;
}

export function onboardingProfileSummary(locale, model, effort) {
  const modelNames = {
    "deepseek-flash": "DeepSeek V4.1 Flash",
    "deepseek-v4-flash": "DeepSeek V4 Flash",
    "deepseek-v4-pro": "DeepSeek V4 Pro",
    "gpt-5.6-terra": "GPT-5.6 Terra",
    "gpt-5.6-sol": "GPT-5.6 Sol",
    "gpt-5.6-luna": "GPT-5.6 Luna",
    "glm-5.2": "GLM-5.2",
    "glm-4.7-flash": "GLM-4.7 Flash",
  };
  const modelName = Object.hasOwn(modelNames, model) ? modelNames[model] : model;
  const effortCopy = {
    auto: "reasoningAuto",
    off: "reasoningOff",
    low: "reasoningLow",
    high: "reasoningHigh",
    max: "reasoningMax",
  }[effort];
  return effortCopy === undefined ? modelName : `${modelName} · ${onboardingCopy(locale, effortCopy)}`;
}

export function onboardingReason(locale, reason) {
  const key = `reason.${reason}`;
  if (messages[key] !== undefined) return onboardingCopy(locale, key);
  return `${onboardingCopy(locale, "unknownReason")} (${reason})`;
}

export function onboardingCopyCatalog(locale) {
  return Object.values(messages).map((message) => locale === "zh-CN" ? message.zh : message.en);
}
