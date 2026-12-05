import { afterEach, expect, test } from "bun:test";
import { SyntaxStyle } from "@opentui/core";
import { MockTreeSitterClient } from "@opentui/core/testing";
import { testRender } from "@opentui/react/test-utils";
import { act } from "react";

let destroy: (() => void) | undefined;
let ownedStyle: SyntaxStyle | undefined;
let ownedTreeSitter: MockTreeSitterClient | undefined;

afterEach(async () => {
  const ownedDestroy = destroy;
  const currentTreeSitter = ownedTreeSitter;
  const currentStyle = ownedStyle;
  destroy = undefined;
  ownedTreeSitter = undefined;
  ownedStyle = undefined;
  const failures: unknown[] = [];
  for (const cleanup of [
    () => act(async () => { ownedDestroy?.(); }),
    () => currentTreeSitter?.destroy(),
    () => currentStyle?.destroy(),
  ]) {
    try {
      await cleanup();
    } catch (failure) {
      failures.push(failure);
    }
  }
  if (failures.length > 0) {
    throw new AggregateError(failures, "Terminal render fixture cleanup failed");
  }
});

test("OpenTUI React renders a Markdown intrinsic", async () => {
  const style = SyntaxStyle.fromTheme([]);
  ownedStyle = style;
  const treeSitter = new MockTreeSitterClient();
  ownedTreeSitter = treeSitter;
  const rendered = await testRender(
    <markdown
      content="Markdown smoke text"
      syntaxStyle={style}
      streaming
      width="100%"
      flexShrink={0}
      treeSitterClient={treeSitter}
    />,
    { width: 60, height: 10 },
  );
  destroy = () => rendered.renderer.destroy();
  await act(async () => {
    treeSitter.resolveAllHighlightOnce();
    await Promise.resolve();
  });
  await rendered.renderOnce();
  expect(rendered.captureCharFrame()).toContain("Markdown smoke text");
});
