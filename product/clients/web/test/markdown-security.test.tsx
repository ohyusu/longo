import type { PlatformBridge } from "@ohyusu/longo-app-client/platform";
import { supported, unsupported } from "@ohyusu/longo-app-client/platform";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, test, vi } from "vitest";
import MarkdownRenderer from "@/foundation/markdown/markdown-renderer";
import { WorkspaceFileLinkContext } from "@/foundation/markdown/workspace-file-link-context";

afterEach(() => {
  Object.defineProperty(window, "longoDesktop", {
    configurable: true,
    value: undefined,
  });
});

describe("untrusted Markdown rendering", () => {
  test("opens a deliberate file link through a scoped preview intent, never a native URL", async () => {
    const open = vi.fn();
    render(<WorkspaceFileLinkContext.Provider value={open}>
      <MarkdownRenderer markdown="[Inspect code](src/space%20name.java#L42C7) [Blocked](javascript:42)" streaming={false} />
    </WorkspaceFileLinkContext.Provider>);
    const link = screen.getByRole("button", { name: "Inspect code" });
    expect(link.getAttribute("title")).toBe("src/space name.java:42");
    await userEvent.click(link);
    expect(open).toHaveBeenCalledExactlyOnceWith({ path: "src/space name.java", startLine: 42 });
    expect(screen.queryByRole("button", { name: "Blocked" })).toBeNull();
    expect(document.querySelector("a[href]")).toBeNull();
  });

  test("does not render raw HTML, executable content, or tracking images", () => {
    const { container } = render(
      <MarkdownRenderer
        markdown={'<script>alert(1)</script>\n<img src="https://tracker.example/pixel" onerror="alert(2)">\n![pixel](https://tracker.example/markdown.png)'}
        streaming={false}
      />,
    );

    expect(container.querySelector("script")).toBeNull();
    expect(container.querySelector("img")).toBeNull();
    expect(container.querySelector("iframe, style, video, audio")).toBeNull();
    expect(container.innerHTML).not.toContain("onerror");
  });

  test("blocks dangerous and ambiguous destinations without making them interactive", () => {
    render(
      <MarkdownRenderer
        markdown={'[script](javascript:alert(1)) [file](file:///tmp/secret) [relative](README.md) [credentials](https://user:secret@example.com/)'}
        streaming={false}
      />,
    );

    expect(screen.queryByRole("button")).toBeNull();
    expect(screen.queryByRole("link")).toBeNull();
    expect(screen.getByText(/script/u)).toBeTruthy();
    expect(screen.getByText(/file/u)).toBeTruthy();
    expect(screen.getByText(/relative/u)).toBeTruthy();
    expect(screen.getByText(/credentials/u)).toBeTruthy();
  });

  test("routes admitted external links through the host bridge exactly once", async () => {
    const openExternalUrl = vi.fn(async () => supported<void>(undefined));
    Object.defineProperty(window, "longoDesktop", {
      configurable: true,
      value: platform(openExternalUrl),
    });
    render(
      <MarkdownRenderer
        markdown="[Open review](https://example.com/review?q=1)"
        streaming={false}
      />,
    );

    const link = screen.getByRole("button", { name: "Open review" });
    expect(link.getAttribute("data-markdown-link")).toBe("external");
    expect(document.querySelector("a[href]")).toBeNull();
    await userEvent.click(link);
    await waitFor(() => expect(openExternalUrl).toHaveBeenCalledTimes(1));
    expect(openExternalUrl).toHaveBeenCalledWith("https://example.com/review?q=1");
  });
});

function platform(
  openExternalUrl: PlatformBridge["openExternalUrl"],
): PlatformBridge {
  return {
    host: "desktop",
    selectWorkspace: async () => unsupported("unused"),
    listRecentWorkspaces: async () => unsupported("unused"),
    openWorkspace: async () => unsupported("unused"),
    revealWorkspace: async () => unsupported("unused"),
    revealFile: async () => unsupported("unused"),
    openInExternalEditor: async () => unsupported("unused"),
    openExternalUrl,
    showNotification: async () => unsupported("unused"),
    setWindowTitle: async () => supported(undefined),
    setProductLocale: async () => supported(undefined),
    onMenuCommand: () => () => undefined,
    onNotificationActivated: () => () => undefined,
    onWorkspaceTransition: () => () => undefined,
    setBadge: async () => unsupported("unused"),
    getPlatform: async () => supported("test"),
    getAppVersion: async () => supported("test"),
    checkUpdate: async () => unsupported("unused"),
    restartProduct: async () => supported(undefined),
    restartToUpdate: async () => unsupported("unused"),
    getProductConfiguration: async () => unsupported("unused"),
    listProductProviderConnections: async () => unsupported("unused"),
    listProductProviderModels: async () => unsupported("unused"),
    checkProductConfiguration: async () => unsupported("unused"),
    saveProductConfiguration: async () => unsupported("unused"),
    removeProductCredential: async () => unsupported("unused"),
  };
}
