export type SignedReleasePlatform = "darwin" | "win32";

export function releaseEnvironmentFailure(
  platform: NodeJS.Platform,
  environment: Readonly<Record<string, string | undefined>>,
): string | undefined {
  if (platform !== "darwin" && platform !== "win32") {
    return `Signed Desktop packaging is unsupported on ${platform}`;
  }

  const missingSigning = ["CSC_LINK", "CSC_KEY_PASSWORD"]
    .filter((name) => !bounded(environment[name]));
  if (missingSigning.length > 0) {
    return `Missing ${platform === "darwin" ? "macOS" : "Windows"} signing environment: ${missingSigning.join(", ")}`;
  }

  if (platform === "darwin") {
    const hasApiKey = bounded(environment.APPLE_API_KEY)
      && bounded(environment.APPLE_API_KEY_ID)
      && bounded(environment.APPLE_API_ISSUER);
    const hasKeychainProfile = bounded(environment.APPLE_KEYCHAIN_PROFILE);
    if (!hasApiKey && !hasKeychainProfile) {
      return "Notarization requires APPLE_API_KEY/APPLE_API_KEY_ID/APPLE_API_ISSUER or APPLE_KEYCHAIN_PROFILE";
    }
  }
  return undefined;
}

if (import.meta.main) {
  const failure = releaseEnvironmentFailure(process.platform, process.env);
  if (failure !== undefined) throw new Error(failure);
}

function bounded(value: string | undefined): boolean {
  return value !== undefined && value.length > 0 && value.length <= 16_384
    && !/[\r\n\0]/u.test(value);
}
