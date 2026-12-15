import './offlineMonaco'
import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import '@/styles/index.scss'
import '@/styles/element-override.scss'
import '@/styles/compact-workbench.scss'
import '@/styles/theme-tokens.scss'
import '@/styles/theme-components.scss'
import '@/styles/theme-buttons.scss'
import '@/styles/scrollbars.scss'
import '@/styles/content-reference.scss'
import { applyTheme } from '@/theme/themeRuntime'
import Preview from './Preview.vue'
import './preview.css'

applyTheme({})
createApp(Preview).use(ElementPlus, { size: 'small', locale: zhCn }).mount('#app')
