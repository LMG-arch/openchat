import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// base 必须与 server-jvm ConsoleRoutes 的挂载路径一致（/console/）；
// 构建产物输出 web/console/dist，由 server/jvm 打包为 main resources，
// 经本服务器自身在 /console 提供（T-P1-10 判据：静态资源由本服务器提供）。
export default defineConfig({
  base: '/console/',
  plugins: [vue()],
})
