import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "e2e",
  timeout: 125000,
  expect: { timeout: 13000 },
  use: {
    actionTimeout: 14000,
    baseURL: process.env.TF_UI_URL ?? "http://127.0.0.1:5173",
    viewport: { width: 1440, height: 960 },
    trace: "off",
  },
});
