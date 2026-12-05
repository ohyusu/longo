import { describe, expect, it } from "bun:test";
import { spawnCommand } from "./windows-batch-command.ts";

describe("spawnCommand", () => {
  it("keeps native and POSIX commands on the direct argv path", () => {
    expect(spawnCommand("/repo/mvnw", ["-q", "test"], "darwin", {})).toEqual({
      argv: ["/repo/mvnw", "-q", "test"],
    });
    expect(spawnCommand("C:\\tools\\java.exe", ["-version"], "win32", {})).toEqual({
      argv: ["C:\\tools\\java.exe", "-version"],
    });
  });

  it("routes a Windows Maven wrapper through the trusted command interpreter", () => {
    expect(spawnCommand("C:\\repo path\\mvnw.cmd", ["-q", "-DskipTests", "install"], "win32", {
      ComSpec: "C:\\Windows\\System32\\cmd.exe",
    })).toEqual({
      argv: [
        "C:\\Windows\\System32\\cmd.exe",
        "/d",
        "/s",
        "/c",
        '""C:\\repo path\\mvnw.cmd" "-q" "-DskipTests" "install""',
      ],
      windowsVerbatimArguments: true,
    });
  });

  it("fails closed on batch tokens cmd.exe could expand or split across lines", () => {
    expect(() => spawnCommand("C:\\%TEMP%\\mvnw.cmd", [], "win32", {})).toThrow("cannot round-trip");
    expect(() => spawnCommand("mvnw.cmd", ["safe\nwhoami"], "win32", {})).toThrow("cannot round-trip");
  });
});
