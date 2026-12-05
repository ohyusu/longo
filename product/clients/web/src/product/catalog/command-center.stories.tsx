import type { Meta, StoryObj } from "@storybook/react-vite";
import { useMemo } from "react";
import { CommandRegistry } from "@/foundation/commands/command-registry";
import { CommandCenter } from "@/product/command/command-center";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

function CommandCenterCatalog() {
  const fixture = useMemo(() => createWorkbenchFixture(), []);
  const registry = useMemo(() => {
    const value = new CommandRegistry();
    value.register({ id: "session.new", label: "新建任务", shortcut: "Mod+N", enabled: () => true, execute: () => undefined });
    value.register({ id: "review.open", label: "打开变更审查", shortcut: "Mod+Shift+R", enabled: () => true, execute: () => undefined });
    value.register({ id: "project.switch", label: "切换项目", enabled: () => true, execute: () => undefined });
    value.register({ id: "app.settings", label: "打开设置", enabled: () => true, execute: () => undefined });
    return value;
  }, []);
  const recentTasks = fixture.sessions.map((session) => ({
    workspacePath: fixture.productHost.workspacePath,
    projectName: fixture.productHost.workspaceName,
    current: true,
    session,
  }));
  return (
    <div className="min-h-screen bg-[var(--workspace)]">
      <CommandCenter
        registry={registry}
        open
        onOpenChange={() => undefined}
        recentTasks={recentTasks}
        searchTasks={async () => ({ matches: recentTasks, totalMatches: recentTasks.length, truncated: false })}
        searchReferences={async () => ({
          references: [{
            id: `workspace-ref:${"a".repeat(64)}`,
            type: "file" as const,
            label: "OrderService.java",
            path: "src/main/java/OrderService.java",
          }],
          coverage: "COMPLETE",
          totalMatches: 1,
          truncated: false,
          truncationReasons: [],
        })}
        canOpenOtherProjects
        onOpenTask={() => undefined}
        onSelectReference={() => undefined}
      />
    </div>
  );
}

const meta = {
  title: "Product/Navigation/Command Center",
  component: CommandCenterCatalog,
  parameters: { layout: "fullscreen" },
} satisfies Meta<typeof CommandCenterCatalog>;

export default meta;
type Story = StoryObj<typeof meta>;

export const Default: Story = {};
