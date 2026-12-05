import { afterEach, describe, expect, it, vi } from "vitest";
import { authenticateRendererHost } from "@/app/bootstrap/authenticate-browser";

describe("Browser Renderer authentication", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState(null, "", "/");
  });

  it("removes the one-time capability before exchanging it for a process session", async () => {
    window.history.replaceState(
      null,
      "",
      "/#token=one-time-secret&session=session-42",
    );
    const requests: Array<{
      readonly input: string;
      readonly init: RequestInit | undefined;
    }> = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(window.location.hash).toBe("");
      expect(window.location.search).toBe("?session=session-42");
      requests.push({ input: String(input), init });
      return new Response(null, { status: 204 });
    }));

    await expect(authenticateRendererHost({ development: false })).resolves.toEqual({
      host: "browser",
      initialSessionId: "session-42",
    });
    expect(requests).toEqual([
      {
        input: "/_bootstrap",
        init: {
          method: "POST",
          credentials: "same-origin",
          headers: { "Content-Type": "text/plain" },
          body: "one-time-secret",
        },
      },
      {
        input: "/_session",
        init: { method: "POST", credentials: "same-origin" },
      },
    ]);
  });

  it("uses an existing HttpOnly session without replaying bootstrap", async () => {
    window.history.replaceState(null, "", "/?session=session-existing");
    const fetchMock = vi.fn(async () => new Response(null, { status: 204 }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(authenticateRendererHost({ development: false })).resolves.toEqual({
      host: "browser",
      initialSessionId: "session-existing",
    });
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(fetchMock).toHaveBeenCalledWith("/_session", {
      method: "POST",
      credentials: "same-origin",
    });
  });

  it("rejects a spent capability without attempting the session endpoint", async () => {
    window.history.replaceState(null, "", "/#token=spent-secret");
    const fetchMock = vi.fn(async () => new Response(null, { status: 403 }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(authenticateRendererHost({ development: false })).rejects.toThrow(
      "startup.bootstrapRejected",
    );
    expect(window.location.hash).toBe("");
    expect(fetchMock).toHaveBeenCalledOnce();
  });

  it("does not admit an invalid fragment task identity", async () => {
    window.history.replaceState(null, "", "/#session=%2Foutside");
    vi.stubGlobal("fetch", vi.fn(async () => new Response(null, { status: 204 })));

    await expect(authenticateRendererHost({ development: false })).resolves.toEqual({
      host: "browser",
    });
    expect(window.location.href).toBe("http://localhost:3000/");
  });

  it("reports a missing process session after a successful exchange", async () => {
    window.history.replaceState(null, "", "/#token=fresh-secret");
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(new Response(null, { status: 401 }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(authenticateRendererHost({ development: false })).rejects.toThrow(
      "startup.browserSessionMissing",
    );
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("keeps the Vite development host free of production authentication calls", async () => {
    window.history.replaceState(null, "", "/?session=session-dev#token=fixture-only");
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);

    await expect(authenticateRendererHost({ development: true })).resolves.toEqual({
      host: "browser",
      initialSessionId: "session-dev",
    });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
