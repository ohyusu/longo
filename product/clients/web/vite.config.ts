/// <reference types="vitest/config" />
import { fileURLToPath, URL } from "node:url";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

const projectRoot = fileURLToPath(new URL(".", import.meta.url));
export default defineConfig({
  base: "/",
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: [
      {
        find: /^shiki$/u,
        replacement: fileURLToPath(new URL("./src/foundation/diff/pierre-shiki.ts", import.meta.url)),
      },
      {
        find: /^@pierre\/theming\/themes$/u,
        replacement: fileURLToPath(new URL("./src/foundation/diff/pierre-themes.ts", import.meta.url)),
      },
      {
        find: "@",
        replacement: fileURLToPath(new URL("./src", import.meta.url)),
      },
    ],
  },
  build: {
    outDir: fileURLToPath(new URL("./dist/", import.meta.url)),
    emptyOutDir: true,
    sourcemap: false,
    rollupOptions: {
      output: {
        entryFileNames: "bootstrap.js",
        chunkFileNames: "assets/[name]-[hash].js",
        codeSplitting: {
          groups: [{
            name: "product-icons",
            test: /[\\/]node_modules[\\/]lucide-react[\\/]/u,
          }, {
            name: "product-i18n",
            test: /[\\/]i18n[\\/](?:product-i18n\.tsx|product-messages-zh\.ts|runtime-failure-messages-zh\.ts)$/u,
          }, {
            // Keep the Markdown engine lazy and distinct from the small renderer
            // adapter. Shared dependencies must remain available to other entries.
            name: "streamdown",
            test: /[\\/]node_modules[\\/]streamdown[\\/]/u,
            entriesAware: true,
          }],
        },
        assetFileNames: (assetInfo) => assetInfo.names.some(
          (name) => name.endsWith(".css"),
        ) ? "app.css" : "assets/[name]-[hash][extname]",
      },
    },
  },
  server: {
    host: "127.0.0.1",
  },
  test: {
    environment: "jsdom",
    // Node's Web Storage globals can shadow jsdom's browser objects.
    execArgv: process.allowedNodeEnvironmentFlags.has("--no-experimental-webstorage")
      ? ["--no-experimental-webstorage"]
      : [],
    setupFiles: ["./test/setup.ts"],
    include: ["test/**/*.test.{ts,tsx}"],
  },
  cacheDir: `${projectRoot}/node_modules/.vite`,
});
