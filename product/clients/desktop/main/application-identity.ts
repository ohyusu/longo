const PRODUCT_NAME = "Longo Code";
const PRODUCT_APP_ID = "io.github.ohyusu.longo.code";

/** Keeps Electron's internal source identity separate from packaged app storage. */
export function desktopApplicationName(packaged: boolean): string {
  return packaged ? PRODUCT_NAME : `${PRODUCT_NAME} Dev`;
}

export function desktopApplicationId(packaged: boolean): string {
  return packaged ? PRODUCT_APP_ID : `${PRODUCT_APP_ID}.dev`;
}

export interface DesktopApplicationIdentityHost {
  readonly isPackaged: boolean;
  setName(name: string): void;
  setDesktopName(name: string): void;
  setAppUserModelId(id: string): void;
}

/** Applies Product-owned identity before Electron resolves profiles and windows. */
export function configureDesktopApplicationIdentity(
  application: DesktopApplicationIdentityHost,
  platform: NodeJS.Platform = process.platform,
): string {
  const name = desktopApplicationName(application.isPackaged);
  const id = desktopApplicationId(application.isPackaged);
  application.setName(name);
  if (platform === "linux") application.setDesktopName(`${id}.desktop`);
  if (platform === "win32") application.setAppUserModelId(id);
  return name;
}
