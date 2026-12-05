export interface SpawnCommand {
  readonly argv: readonly string[];
  readonly windowsVerbatimArguments?: boolean;
}

/**
 * Windows cannot execute .cmd/.bat files directly through CreateProcess.
 * Keep native executables on the direct argv path; route only batch files
 * through cmd.exe with one fully quoted, verbatim command line.
 */
export function spawnCommand(
  executable: string,
  arguments_: readonly string[],
  platform: NodeJS.Platform = process.platform,
  environment: Readonly<NodeJS.ProcessEnv> = process.env,
): SpawnCommand {
  if (platform !== "win32" || !/\.(?:bat|cmd)$/iu.test(executable)) {
    return { argv: [executable, ...arguments_] };
  }
  const commandLine = [executable, ...arguments_]
    .map(quoteBatchToken)
    .join(" ");
  return {
    argv: [environment.ComSpec ?? environment.COMSPEC ?? "cmd.exe", "/d", "/s", "/c", `"${commandLine}"`],
    windowsVerbatimArguments: true,
  };
}

function quoteBatchToken(value: string): string {
  if (/[\u0000\r\n%]/u.test(value)) {
    throw new Error("Windows batch command contains a character that cannot round-trip safely");
  }
  return `"${value.replaceAll('"', '""')}"`;
}
