import { afterEach, expect, test } from "vitest";
import { cleanup, renderHook } from "@testing-library/react";
import type { ReactNode } from "react";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { useSessionI18n } from "@/product/i18n/session-authority-i18n";
import { useSettingsI18n } from "@/product/i18n/settings-surface-i18n";
afterEach(cleanup);
const wrapper = ({ children }: { readonly children: ReactNode }) => <ProductI18nProvider locale="en-US">{children}</ProductI18nProvider>;
test("feature catalogs preserve i18n identity across ordinary rerenders", () => {
  const settings = renderHook(() => useSettingsI18n(), { wrapper });
  const session = renderHook(() => useSessionI18n(), { wrapper });
  const previousSettings = settings.result.current, previousSession = session.result.current;
  settings.rerender(); session.rerender();
  expect(settings.result.current).toBe(previousSettings);
  expect(session.result.current).toBe(previousSession);
});
test("Session disclosure keeps directory names literal", () => {
  const session = renderHook(() => useSessionI18n(), { wrapper });
  const paths = "src/$&/$$/$`/$'/new";
  expect(session.result.current.t("session.operation.directories", { paths }))
    .toBe(`Directories to create: ${paths}`);
});

test("Session disclosure does not reinterpret an input name as another placeholder", () => {
  const session = renderHook(() => useSessionI18n(), { wrapper });
  const name = "private-{bytes}-input";
  expect(session.result.current.t("session.operation.inputBytes", { name, bytes: 12 }))
    .toBe(`${name}: 12 bytes`);
  expect(session.result.current.t("session.operation.inputBytes", { bytes: 12, name }))
    .toBe(`${name}: 12 bytes`);
});

test("Settings catalog keeps literal variable values", () => {
  const settings = renderHook(() => useSettingsI18n(), { wrapper });
  const version = "1.2.3+review.$&.$$";
  expect(settings.result.current.t("settings.updateCurrent", { version }))
    .toBe(`Up to date · ${version}`);
});
