import { spawn } from "node:child_process";

/** Builds the shell-free Windows command for one authenticated Host PID. */
export function exactWindowsTreeKillArguments(pid: number): readonly string[] {
  if (!Number.isSafeInteger(pid) || pid < 1) {
    throw new Error("Java Host PID must be a positive safe integer");
  }
  return Object.freeze(["/PID", String(pid), "/T", "/F"]);
}

export function runWindowsTreeKill(pid: number): Promise<boolean> {
  return new Promise((resolvePromise) => {
    const killer = spawn("taskkill.exe", exactWindowsTreeKillArguments(pid), {
      shell: false,
      windowsHide: true,
      stdio: "ignore",
    });
    let settled = false;
    const finish = (succeeded: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timeout);
      resolvePromise(succeeded);
    };
    const timeout = setTimeout(() => {
      killer.kill("SIGKILL");
      finish(false);
    }, 5_000);
    killer.once("error", () => finish(false));
    killer.once("exit", (code, signal) => finish(code === 0 && signal === null));
  });
}

export function javaHostPidAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (cause) {
    return (cause as NodeJS.ErrnoException).code !== "ESRCH";
  }
}
