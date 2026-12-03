import { h, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import VersionRestoreOptions from '@/components/common/VersionRestoreOptions.vue'

export { versionDisplayLabel } from './resourceVersion'

export async function chooseVersionRestore(version) {
  const mode = ref('NEW')
  try {
    await ElMessageBox({
      title: '恢复历史版本',
      message: () => h(VersionRestoreOptions, { version, modelValue: mode.value, 'onUpdate:modelValue': value => { mode.value = value } }),
      showCancelButton: true,
      confirmButtonText: '恢复并编辑',
      cancelButtonText: '取消',
      closeOnClickModal: false,
    })
    return mode.value
  } catch (error) {
    if (error === 'cancel' || error === 'close') return null
    throw error
  }
}
