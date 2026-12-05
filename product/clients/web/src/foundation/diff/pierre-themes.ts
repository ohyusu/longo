import { createThemeCollection } from "@pierre/theming";
import { normalizeTheme, type ThemeRegistration } from "shiki/core";

type ThemeDescriptor = {
  readonly name: string;
  readonly collection: string;
  readonly colorScheme: "light" | "dark";
  readonly load: () => Promise<ThemeRegistration>;
};

export function createTheme(options: ThemeDescriptor): ThemeDescriptor {
  return {
    ...options,
    load: async () => normalizeTheme(await options.load()),
  };
}

const theme = (
  name: "github-light-high-contrast" | "github-dark-high-contrast",
  colorScheme: "light" | "dark",
  load: () => Promise<{ default: ThemeRegistration }>,
): ThemeDescriptor => createTheme({
  name,
  collection: "shiki",
  colorScheme,
  load: async () => (await load()).default,
});

export const shikiThemes = createThemeCollection({
  themes: [
    theme("github-light-high-contrast", "light", () => import("@shikijs/themes/github-light-high-contrast")),
    theme("github-dark-high-contrast", "dark", () => import("@shikijs/themes/github-dark-high-contrast")),
  ],
});

// Longo never selects Pierre's branded themes. The empty collection
// satisfies its registration hook without pulling ten unused theme assets.
export const pierreThemes = createThemeCollection({ themes: [] });
export const themes = createThemeCollection({ themes: [pierreThemes, shikiThemes] });
