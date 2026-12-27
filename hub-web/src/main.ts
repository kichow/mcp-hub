import { createApp } from 'vue'
// 基础样式（CSS 变量等）；组件样式随按需引入的组件加载
import 'element-plus/theme-chalk/base.css'
// ElMessage、ElMessageBox 在脚本里直接调用，不经过模板，样式需手动引入
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
// Element Plus 的深色变量，在 html.dark 上生效
import 'element-plus/theme-chalk/dark/css-vars.css'
// 主题令牌与 Element Plus 变量覆盖，必须在上面几项之后引入
import './styles/theme.css'
import App from './App.vue'
import { createAppRouter } from './router'
import { initColorScheme } from './theme/colorScheme'

// 挂载前先按系统深浅色设置 html.dark，避免先闪一下浅色
initColorScheme()
createApp(App).use(createAppRouter()).mount('#app')
