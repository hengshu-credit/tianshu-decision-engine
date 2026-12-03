export const VARIABLE_SOURCE_OPTIONS = [
  {
    value: 'INPUT',
    label: '请求输入',
    help: '由调用方在执行规则时传入',
  },
  {
    value: 'API',
    label: '外数接口',
    help: '执行时调用已经审批生效的 API',
  },
  {
    value: 'DB',
    label: '数据库查询',
    help: '通过只读 SQL 获取业务数据',
  },
  {
    value: 'SFTP',
    label: 'SFTP 文件',
    help: '从连接池读取远端合同、图片或其他文件',
  },
  {
    value: 'LIST',
    label: '名单匹配',
    help: '判断输入是否命中一个或多个名单',
  },
  {
    value: 'COMPUTED',
    label: '规则计算结果',
    help: '由规则动作或表达式在运行中写入',
  },
  {
    value: 'DERIVED',
    label: '衍生变量',
    help: '上游字段计算、内部进件聚合与多级关联',
  },
  {
    value: 'CONSTANT',
    label: '固定常量',
    help: '始终使用配置好的固定值',
  },
]
