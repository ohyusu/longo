import { defineConfig, devices } from "@playwright/test";

const requestedPort = process.env.LONGO_WEB_TEST_PORT ?? "4183";
if (!/^\d{1,5}$/u.test(requestedPort)) {
  throw new Error("LONGO_WEB_TEST_PORT must be a decimal TCP port");
}
const testPort = Number(requestedPort);
if (testPort < 1_024 || testPort > 65_535) {
  throw new Error("LONGO_WEB_TEST_PORT must be between 1024 and 65535");
}
const testOrigin = `http://127.0.0.1:${testPort}`;

export default defineConfig({
  testDir: "./test/e2e",
  fullyParallel: false,
  retries: 0,
  reporter: "line",
  use: {
    baseURL: testOrigin,
    locale: "zh-CN",
    timezoneId: "Asia/Shanghai",
    trace: "retain-on-failure",
  },
  webServer: {
    command: `bun run dev --host 127.0.0.1 --port ${testPort} --strictPort`,
    url: testOrigin,
    // Reusing an arbitrary process that happens to own the test port can make
    // a stale Renderer look green. Local reuse remains available, but only as
    // an explicit developer choice after they have verified that process.
    reuseExistingServer: process.env.LONGO_REUSE_WEB_TEST_SERVER === "1",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
