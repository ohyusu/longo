import { describe, expect, it, vi } from "vitest";
import { sessionNavigationId, writeSessionNavigation } from "@/app/navigation/session-navigation";

describe("task navigation", () => {
  it("reads only bounded task identities", () => {
    expect(sessionNavigationId({ search: "?session=session_42" } as Location)).toBe("session_42");
    expect(sessionNavigationId({ search: "?session=%2Foutside" } as Location)).toBeUndefined();
    expect(sessionNavigationId({ search: "?session=" } as Location)).toBeUndefined();
  });

  it("preserves other product query state while writing a task entry", () => {
    const pushState = vi.fn();
    const replaceState = vi.fn();
    writeSessionNavigation(
      "session-previous",
      "push",
      { href: "http://127.0.0.1:4173/?fixture=changes-ready#token=secret" } as Location,
      { pushState, replaceState },
    );
    expect(pushState).toHaveBeenCalledWith(
      null,
      "",
      "/?fixture=changes-ready&session=session-previous",
    );
    expect(replaceState).not.toHaveBeenCalled();
  });

  it("removes the task identity for a new-task entry", () => {
    const pushState = vi.fn();
    writeSessionNavigation(
      "",
      "push",
      { href: "http://127.0.0.1:4173/?fixture=changes-ready&session=session-current" } as Location,
      { pushState, replaceState: vi.fn() },
    );
    expect(pushState).toHaveBeenCalledWith(null, "", "/?fixture=changes-ready");
  });
});
