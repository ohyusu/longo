import type { PlatformMenuCommand } from "@ohyusu/longo-app-client/platform";
import type { CommandId } from "@/foundation/commands/command-registry";

const PLATFORM_MENU_COMMAND_IDS = {
  "new-task": "session.new",
  "select-project": "project.switch",
  "reveal-project": "project.reveal",
  "open-command-center": "app.commandPalette",
  "previous-task": "session.previous",
  "next-task": "session.next",
  "open-settings": "app.settings",
  "open-updates": "app.updates",
} as const satisfies Record<PlatformMenuCommand, CommandId>;

export function platformMenuCommandId(command: PlatformMenuCommand): CommandId {
  return PLATFORM_MENU_COMMAND_IDS[command];
}

export function platformMenuCommandAdmitted(
  command: PlatformMenuCommand,
  modalOpen: boolean,
  settingsOpen: boolean,
): boolean {
  return !modalOpen || (command === "open-updates" && settingsOpen);
}
