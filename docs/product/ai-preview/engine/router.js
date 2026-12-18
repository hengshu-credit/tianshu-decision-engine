import { createRouter, createMemoryHistory } from 'vue-router'

// 仅给离线预览提供 history，路由路径与组件来自控制台。
export default createRouter({ history: createMemoryHistory(), routes: [] })
