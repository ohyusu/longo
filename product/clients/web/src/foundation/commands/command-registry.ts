export type CommandId =
  | "session.new"
  | "session.handoff"
  | "session.search"
  | "session.next"
  | "session.previous"
  | "session.archive"
  | "composer.focus"
  | "composer.send"
  | "composer.queue"
  | "composer.steer"
  | "composer.interruptAndSend"
  | "composer.saveInputEdit"
  | "composer.attach"
  | "composer.insertReference"
  | "review.open"
  | "review.nextFile"
  | "review.previousFile"
  | "terminal.toggle"
  | "run.cancel"
  | "project.switch"
  | "project.newWorktree"
  | "project.reveal"
  | "app.settings"
  | "app.updates"
  | "app.commandPalette";

export interface CommandDefinition {
  readonly id: CommandId;
  readonly label: string;
  readonly shortcut?: string;
  readonly enabled: () => boolean;
  readonly execute: () => void | Promise<void>;
}

export class CommandRegistry {
  private readonly commands = new Map<CommandId, CommandDefinition>();

  register(command: CommandDefinition): () => void {
    if (this.commands.has(command.id)) {
      throw new Error(`Command already registered: ${command.id}`);
    }
    this.commands.set(command.id, command);
    return () => {
      if (this.commands.get(command.id) === command) this.commands.delete(command.id);
    };
  }

  has(id: CommandId): boolean {
    return this.commands.has(id);
  }

  isEnabled(id: CommandId): boolean {
    return this.commands.get(id)?.enabled() ?? false;
  }

  async execute(id: CommandId): Promise<boolean> {
    const command = this.commands.get(id);
    if (command === undefined || !command.enabled()) return false;
    await command.execute();
    return true;
  }

  list(): readonly CommandDefinition[] {
    return Object.freeze([...this.commands.values()]);
  }
}
