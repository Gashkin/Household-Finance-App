import {defineConfig} from '@playwright/test';
export default defineConfig({
  testDir:'./e2e',testMatch:'home-device-privacy.spec.ts',workers:1,
  use:{baseURL:'http://127.0.0.1:43903',launchOptions:process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE?{executablePath:process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE}:{}},
  webServer:{command:'npm run dev -- --host 127.0.0.1 --port 43903 --strictPort',url:'http://127.0.0.1:43903',timeout:30000}
});
