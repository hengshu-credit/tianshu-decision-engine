import { createApp } from 'vue'
import { provideGlobalConfig } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import WorkspaceUi from '@/plugins/workspaceUi'
import 'element-plus/dist/index.css'
import '@/styles/index.scss'
import '@/styles/element-override.scss'
import '@/styles/compact-workbench.scss'
import '@/styles/theme-tokens.scss'
import '@/styles/theme-components.scss'
import '@/styles/theme-buttons.scss'
import '@/styles/management-tables.scss'
import '@/styles/scrollbars.scss'
import router from './governance.js'
import BillingPreview from './BillingPreview.vue'
import './preview.css'

const app = createApp(BillingPreview)
provideGlobalConfig({ size: 'small', locale: zhCn }, app, true)
app.config.globalProperties.$router = router
app.use(WorkspaceUi)
app.mount('#app')
