import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api/v2': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true,
        timeout: 0,
        proxyTimeout: 0,
        configure(proxy) {
          proxy.on('error', (err, _req, res) => {
            console.warn('[vite-proxy] /api/v2 error:', err.message)
            if (res && 'headersSent' in res && !res.headersSent) {
              res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' })
              res.end(JSON.stringify({ success: false, code: 'UPSTREAM_ERROR', message: '后端服务暂不可用，请稍后重试' }))
            }
          })
          proxy.on('proxyReq', (proxyReq) => {
            proxyReq.on('error', () => {
              // ignore aborted upstream request sockets to keep dev server alive
            })
          })
          proxy.on('proxyRes', (proxyRes, req) => {
            req.on('close', () => {
              if (!proxyRes.complete) {
                proxyRes.destroy()
              }
            })
          })
        },
      },
    },
  },
  build: {
    outDir: 'dist',
    sourcemap: false,
    rollupOptions: {
      output: {
        // 框架与图表独立分包：首屏不再为 ECharts 付下载成本，
        // 且升级业务代码时这些长期稳定的 vendor chunk 仍可命中浏览器缓存。
        manualChunks(id) {
          if (!id.includes('node_modules')) {
            return undefined
          }
          if (id.includes('echarts') || id.includes('zrender')) {
            return 'vendor-echarts'
          }
          if (id.includes('@tanstack')) {
            return 'vendor-query'
          }
          if (id.includes('react-router') || id.includes('@remix-run')) {
            return 'vendor-router'
          }
          if (id.includes('/react-dom/') || id.includes('/react/') || id.includes('/scheduler/')) {
            return 'vendor-react'
          }
          return 'vendor'
        },
      },
    },
  },
})
