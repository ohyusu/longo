import { render, screen } from "@testing-library/react";
import { describe, expect, test } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { DiagnosticCopyAction } from "@/product/errors/diagnostic-copy-action";
import { DiagnosticDisclosure } from "@/product/errors/diagnostic-disclosure";

describe("contextual product diagnostic boundary", () => {
  test("keeps transient diagnostics out of the DOM while retaining a copy action", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <DiagnosticCopyAction evidence="client.result-invalid: initialize returned an invalid result" />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/client\.result-invalid/u)).toBeNull();
    expect(document.querySelector("details")).toBeNull();
  });

  test("keeps persistent diagnostics out of the DOM while retaining a copy action", () => {
    render(
      <ProductI18nProvider locale="zh-CN">
        <DiagnosticDisclosure evidence="client.result-invalid: initialize returned an invalid result" />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("button", { name: "复制诊断信息" })).toBeTruthy();
    expect(screen.queryByText(/client\.result-invalid/u)).toBeNull();
    expect(document.querySelector("details")).toBeNull();
  });
});
