import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { ProductI18nProvider } from "@/product/i18n/product-i18n";
import { ConnectionNotice } from "@/product/shell/workbench";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

describe("ConnectionNotice", () => {
  it("distinguishes terminal closure from recoverable connection progress", () => {
    const fixture = createWorkbenchFixture();
    const view = render(
      <ProductI18nProvider locale="zh-CN">
        <ConnectionNotice projection={{
          ...fixture,
          connection: { ...fixture.connection, status: "closed" },
        }} />
      </ProductI18nProvider>,
    );

    expect(screen.getByRole("alert").getAttribute("data-tone")).toBe("danger");
    expect(screen.getByText("本机连接已关闭，请重启应用。")).toBeTruthy();

    view.rerender(
      <ProductI18nProvider locale="zh-CN">
        <ConnectionNotice projection={{
          ...fixture,
          connection: { ...fixture.connection, status: "resyncing" },
        }} />
      </ProductI18nProvider>,
    );
    expect(screen.getByRole("status").getAttribute("data-tone")).toBe("progress");
    expect(screen.getByText("正在恢复最新状态…")).toBeTruthy();
  });
});
