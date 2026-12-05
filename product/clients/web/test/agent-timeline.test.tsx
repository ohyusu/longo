import { AgentTimeline } from "@/foundation/timeline/agent-timeline";
import { render, screen } from "@testing-library/react";
import { describe, expect, test } from "vitest";

describe("AgentTimeline accessibility", () => {
  test("announces one bounded live state without making virtualized history live", () => {
    render(
      <AgentTimeline
        items={[{ id: "row-1", text: "history" }]}
        getKey={(item) => item.id}
        renderRow={(item) => <article>{item.text}</article>}
        sessionKey="session-1"
        ariaLabel="Agent work log"
        loadingEarlierLabel="Loading earlier"
        backToEndLabel="Back to latest"
        liveAnnouncement="Agent · Responding"
      />,
    );

    expect(screen.getByRole("log").getAttribute("aria-live")).toBe("off");
    expect(screen.getByRole("status").textContent).toBe("Agent · Responding");
  });
});
