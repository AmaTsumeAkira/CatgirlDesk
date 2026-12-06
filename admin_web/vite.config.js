import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  base: '/static/admin/',
  build: {
    outDir: '../static/admin',
    emptyOutDir: true,
    sourcemap: false,
  },
});
