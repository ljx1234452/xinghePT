import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ command, mode }) => ({
  publicDir: command === 'serve' && mode === 'prototype' ? 'public' : false,
  plugins: [vue(), {
    name: 'xinghe-dev-home',
    configureServer(server) {
      server.middlewares.use((request, response, next) => {
        const [pathname, query] = (request.url ?? '').split('?', 2)
        if (pathname !== '/' || (request.method !== 'GET' && request.method !== 'HEAD')) return next()
        const shop = new URLSearchParams(query).get('shop')
        const destination = shop && /^[a-z0-9-]{1,32}$/.test(shop) ? `/live.html#shop/${shop}` : '/live.html'
        response.writeHead(302, { Location: destination }).end()
      })
    },
  }],
  server: {
    proxy: Object.fromEntries(['/api', '/login', '/logout'].map(path => [path, {
      target: process.env.XINGHE_DEV_BACKEND ?? 'http://127.0.0.1:8819',
    }])),
  },
  build: {
    rollupOptions: {
      input: {
        live: fileURLToPath(new URL('./live.html', import.meta.url)),
        platform: fileURLToPath(new URL('./platform.html', import.meta.url)),
        orders: fileURLToPath(new URL('./orders.html', import.meta.url)),
        digital: fileURLToPath(new URL('./digital.html', import.meta.url)),
      },
    },
  },
}))
