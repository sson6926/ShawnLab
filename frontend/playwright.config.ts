import { defineConfig, devices } from '@playwright/test'

const baseURL = 'http://127.0.0.1:5179'

export default defineConfig({
  testDir: './tests',
  use: { ...devices['Desktop Chrome'], baseURL },
  webServer: {
    command: 'npm run build && npm exec -- vite preview --host 127.0.0.1 --port 5179 --strictPort',
    url: baseURL,
  },
})
