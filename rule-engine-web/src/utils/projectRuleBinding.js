import { deleteProjectBinding } from '@/api/definition'

export async function removeProjectRuleBinding(vm, row, projectId) {
  if (!projectId || !row.projectBindingId) {
    vm.$message.warning('未找到项目关联记录，请刷新页面后重试')
    return
  }
  try {
    await vm.$confirm(`确定将全局规则“${row.ruleName}”移出当前项目吗？共享规则本身不会被删除。`)
  } catch {
    return
  }
  try {
    const response = await deleteProjectBinding(row.projectBindingId, projectId)
    vm.$message.success('已生成移出项目审批草稿')
    if (response.data?.id) vm.$router.push('/approval/' + response.data.id)
  } catch (error) {
    if (!error?.requestErrorNotified) vm.$message.error(error?.message || '生成移出项目审批草稿失败')
  }
}
