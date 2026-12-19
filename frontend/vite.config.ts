import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

// The production build lands in the exchange service's static folder, so `java -jar` serves the
// terminal with no separate web server. `npm run dev` proxies the API and the WebSocket to :8074.
export default defineConfig({
  plugins: [react()],
  build: {
    outDir: '../exchange-service/src/main/resources/static',
    emptyOutDir: true,
    sourcemap: false,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://127.0.0.1:8074',
      '/actuator': 'http://127.0.0.1:8074',
      '/ws': { target: 'ws://127.0.0.1:8074', ws: true },
    },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
});
