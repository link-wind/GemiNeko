import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 同源代理（implement-manga-reading D9）：/api → Java API；/media → S3 兼容存储。
// 预签名 URL 按 Host 校验，changeOrigin 保留目标 Host，签名不受影响。
export default defineConfig({
  plugins: [react()],
  build: {
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return
          if (id.includes('/anime4k-webgpu/')) return 'vendor-anime4k'
          if (id.includes('/hls.js/')) return 'vendor-hls'
          if (
            id.includes('/react/') ||
            id.includes('/react-dom/') ||
            id.includes('/react-router/') ||
            id.includes('/react-router-dom/') ||
            id.includes('/scheduler/')
          ) {
            return 'vendor-react'
          }
          if (
            id.includes('/motion/') ||
            id.includes('/framer-motion/') ||
            id.includes('/motion-dom/') ||
            id.includes('/motion-utils/')
          ) {
            return 'vendor-motion'
          }
          if (
            id.includes('/cmdk/') ||
            id.includes('/sonner/')
          ) {
            return 'vendor-ui'
          }
        },
      },
    },
  },
  server: {
    port: 5173,
    host: true,
    headers: {
      'Referrer-Policy': 'no-referrer',
    },
    proxy: {
      '/api': { target: 'http://localhost:8080', changeOrigin: true },
      '/media': { target: 'http://localhost:9000', changeOrigin: true, rewrite: p => p.replace(/^\/media/, '') },
    },
  },
})
