import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [
    react({
      // .js files may contain JSX too
      include: /\.(js|jsx|ts|tsx)$/,
    }),
  ],
  server: {
    proxy: {
      '/api-cp': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/api-cp/, ''),
      },
    },
  },
})
