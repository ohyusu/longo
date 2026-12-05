import type { Preview } from "@storybook/react-vite";
import { useEffect, type ReactNode } from "react";
import "../src/design/theme/index.css";
import {
  ProductI18nProvider,
  type ProductLocale,
  useProductI18n,
} from "../src/product/i18n/product-i18n";

function ProductDocumentState({
  theme,
  children,
}: {
  readonly theme: "light" | "dark";
  readonly children: ReactNode;
}) {
  const i18n = useProductI18n();
  useEffect(() => {
    document.documentElement.lang = i18n.locale;
    document.documentElement.dataset.theme = theme;
  }, [i18n.locale, theme]);
  return children;
}

function ProductStateFrame({
  locale,
  theme,
  children,
}: {
  readonly locale: ProductLocale;
  readonly theme: "light" | "dark";
  readonly children: ReactNode;
}) {
  return (
    <ProductI18nProvider locale={locale}>
      <ProductDocumentState theme={theme}>{children}</ProductDocumentState>
    </ProductI18nProvider>
  );
}

const preview: Preview = {
  initialGlobals: { locale: "zh-CN", theme: "dark" },
  globalTypes: {
    locale: {
      description: "Product language",
      toolbar: {
        icon: "globe",
        items: [
          { value: "zh-CN", title: "简体中文" },
          { value: "en-US", title: "English" },
        ],
      },
    },
    theme: {
      description: "Product appearance",
      toolbar: {
        icon: "paintbrush",
        items: [
          { value: "dark", title: "Dark" },
          { value: "light", title: "Light" },
        ],
      },
    },
  },
  decorators: [
    (Story, context) => (
      <ProductStateFrame
        locale={(context.globals.locale ?? "zh-CN") as ProductLocale}
        theme={(context.globals.theme ?? "dark") as "light" | "dark"}
      >
        <Story />
      </ProductStateFrame>
    ),
  ],
  parameters: {
    a11y: { test: "error" },
    backgrounds: { disable: true },
    controls: { expanded: true },
    layout: "padded",
  },
};

export default preview;
