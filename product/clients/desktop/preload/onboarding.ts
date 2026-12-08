import type { ProductConfigurationInput, ProductModelCatalogInput, ProductProvider } from "@ohyusu/longo-app-client/platform";
import { contextBridge, ipcRenderer } from "electron";
import { DESKTOP_CHANNELS } from "../bridge/channels.js";

contextBridge.exposeInMainWorld("longoOnboarding", Object.freeze({
  platform: process.platform,
  load: () => ipcRenderer.invoke(DESKTOP_CHANNELS.getProductConfiguration),
  listModels: (input: ProductModelCatalogInput) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.listProductProviderModels, input),
  save: (input: ProductConfigurationInput) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.saveProductConfiguration, input),
  openProviderSite: (provider: ProductProvider) =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.onboardingOpenProviderSite, provider),
  continueOffline: () =>
    ipcRenderer.invoke(DESKTOP_CHANNELS.onboardingContinueOffline),
  cancel: () => ipcRenderer.invoke(DESKTOP_CHANNELS.onboardingCancel),
}));
