import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/v1/md': 'http://localhost:8083',
      '/ws': { target: 'ws://localhost:8083', ws: true },
      '/v1/bots': 'http://localhost:8084',
      '/engine': { target: 'http://localhost:8082', rewrite: (p) => p.replace(/^\/engine/, '') },
      '/v1': 'http://localhost:8081',
    },
  },
})
