import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

// https://vite.dev/config/
export default defineConfig({
  plugins: [react(), tailwindcss()],
  define: {
    // Fix for sockjs-client: define global as globalThis
    global: 'globalThis',
  },
  // Only used in a lazily loaded worker: without this the dev server discovers it late and reloads
  // the page while a photo is being chosen.
  optimizeDeps: { include: ['@huggingface/transformers'] },
})
