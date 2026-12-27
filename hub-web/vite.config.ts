import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'

export default defineConfig({
  base: '/admin/',
  plugins: [
    vue(),
    // Element Plus 按需引入：模板里用到的组件和 v-loading 指令自动导入，并带上各自的样式；不生成类型声明文件
    Components({ resolvers: [ElementPlusResolver({ importStyle: 'css' })], dts: false }),
  ],
  build: { outDir: 'dist' },
  server: {
    proxy: {
      // changeOrigin 保持 false，后端看到的 Host 与浏览器 Origin 一致，来源校验才会通过
      '/admin/api': { target: 'http://localhost:8080', changeOrigin: false },
    },
  },
  test: {
    environment: 'jsdom',
    env: { TZ: 'Asia/Shanghai' },
    // 测试默认不处理样式文件（导入得到空串）；主题样式要以文本读入，检查令牌和深色修正
    css: { include: [/src\/styles\/theme\.css/] },
    // element-plus 的 ESM 构建在 Node 下引用 async-validator 的 CJS 默认导出会失败，表单校验形同虚设，需内联处理
    server: { deps: { inline: ['element-plus'] } },
  },
})
