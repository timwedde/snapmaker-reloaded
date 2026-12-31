import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { defineConfig, type Plugin } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'

const monoBold = fileURLToPath(new URL('../assets/IBMPlexMono-Bold.ttf', import.meta.url))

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
