import { computed, ref } from 'vue'
import { listProjectOptions } from '@/api/project'
import { listSftpDatasources } from '@/api/sftp'
import { hasPermission } from '@/security/permissionState'

const personalLocation = {
  key: 'personal', source: 'ENGINE', projectId: null, icon: 'User', name: '我的文件',
  detail: '仅本人可见，可在模型和素材导入时选用。',
}

function projectLocation(row) {
  return {
    key: 'project-' + row.id, source: 'ENGINE', projectId: row.id, icon: 'Briefcase', tag: '项目',
    name: row.projectName || row.projectCode || '项目 #' + row.id,
    detail: [row.projectCode, '本人在此项目中的文件，可供规则读取。'].filter(Boolean).join(' · '),
  }
}

function externalLocation(row) {
  return {
    key: 'external-' + row.id, source: row.id, projectId: null, icon: 'Connection', tag: '外部',
    name: row.datasourceName || row.datasourceCode || 'SFTP #' + row.id,
    detail: [row.projectName, row.datasourceCode, row.host && row.host + ':' + (row.port || 22), row.basePath]
      .filter(Boolean).join(' · ') || '外部 SFTP 服务器',
  }
}

export function canOpenSource(row) {
  return row.id != null && (row.status == null || Number(row.status) === 1)
    && hasPermission('sftp:view', row) && hasPermission('sftp:download', row)
}

// 左侧只保留展示信息和稳定 ID，不为未打开的连接拉取远端文件。
function pageLocations(label, enabled, fetch, allowed, toLocation) {
  const items = ref([])
  const loading = ref(false)
  const error = ref(false)
  const more = ref(false)
  let page = 0
  async function load(reset = false) {
    if (!enabled || loading.value) return
    loading.value = true
    error.value = false
    const pageNum = reset ? 1 : page + 1
    try {
      const { data } = await fetch({ status: 1, pageNum, pageSize: 50 })
      const records = Array.isArray(data) ? data : data.records
      const visible = records.filter(allowed).map(toLocation)
      items.value = reset ? visible : [...items.value, ...visible]
      page = pageNum
      more.value = records.length > 0 && page * (data.size || 50) < data.total
    } catch {
      error.value = true
    } finally {
      loading.value = false
    }
  }
  return { label, items, loading, error, more, load }
}

export function useFileLocations(props) {
  const builtin = props.builtinEnabled && hasPermission('builtin-sftp:download')
  const personal = builtin && hasPermission('builtin-sftp:download', { scope: 'GLOBAL' })
  const external = props.externalEnabled && hasPermission('sftp:view') && hasPermission('sftp:download')
  const projectAllowed = row => row.id != null && hasPermission('builtin-sftp:download', { scope: 'PROJECT', projectId: row.id })
  const projects = pageLocations('项目', builtin, listProjectOptions, projectAllowed, projectLocation)
  const sources = pageLocations('外部连接', external, listSftpDatasources, canOpenSource, externalLocation)
  const pages = [projects, sources]
  const initial = computed(() => {
    if (props.initial && props.initial.id !== 'ENGINE') {
      return external && canOpenSource(props.initial) ? externalLocation(props.initial) : null
    }
    if (builtin && props.projectId && projectAllowed({ id: props.projectId })) {
      return projectLocation({ id: props.projectId })
    }
    return personal ? personalLocation : null
  })
  const locations = computed(() => {
    const all = new Map()
    if (personal) all.set('personal', personalLocation)
    for (const group of pages) {
      for (const item of group.items.value) all.set(item.key, item)
    }
    // 从配置行打开的连接可能在下一页。目录加载完成后仍按原有顺序平铺。
    if (initial.value && !all.has(initial.value.key)) all.set(initial.value.key, initial.value)
    return [...all.values()]
  })
  return { locations, pages, initial }
}
