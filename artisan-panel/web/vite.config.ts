import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { defineConfig, type Plugin, type ProxyOptions } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'

const monoBold = fileURLToPath(new URL('../assets/IBMPlexMono-Bold.ttf', import.meta.url))
const printerUrl = process.env.PRINTER_URL?.replace(/\/$/, '')

function printerProxy(target: string): ProxyOptions {
  return {
    target,
    changeOrigin: true,
    ws: true,
    configure(proxy) {
      proxy.on('proxyReq', (proxyReq) => {
        proxyReq.setHeader('origin', target)
      })
      proxy.on('proxyReqWs', (proxyReq) => {
        proxyReq.setHeader('origin', target)
      })
    },
  }
}

const serveMonoFont: Plugin = {
  name: 'serve-mono-font',
  configureServer(server) {
    server.middlewares.use('/assets/IBMPlexMono-Bold.ttf', (_req, res) => {
      res.setHeader('Content-Type', 'font/ttf')
      res.end(readFileSync(monoBold))
    })
  },
}

export default defineConfig({
  plugins: [svelte(), serveMonoFont],
  server: printerUrl
    ? {
        proxy: Object.fromEntries(
          ['/printer', '/server', '/access', '/api', '/websocket'].map((path) => [
            path,
            printerProxy(printerUrl),
          ]),
        ),
      }
    : undefined,
  build: {
    license: { fileName: 'licenses.txt' },
    target: 'es2020',
    cssCodeSplit: false,
    rolldownOptions: {
      output: {
        entryFileNames: 'assets/app.js',
        assetFileNames: 'assets/app[extname]',
      }
    }
  }
})
