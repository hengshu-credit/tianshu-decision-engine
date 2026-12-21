// 数据库页面和助手共用相同的结构化连接参数，不执行连接测试。
export function buildJdbcUrl(form) {
  const host = (form.host || '').trim()
  const port = form.port
  const databaseName = (form.databaseName || '').trim()
  const params = (form.jdbcParams || '').trim()
  if (!host || !port) return ''
  if (form.dbType === 'MYSQL') {
    if (!databaseName) return ''
    return appendQuestionParams(
      `jdbc:mysql://${host}:${port}/${databaseName}`,
      params
    )
  }
  if (form.dbType === 'POSTGRESQL') {
    if (!databaseName) return ''
    return appendQuestionParams(
      `jdbc:postgresql://${host}:${port}/${databaseName}`,
      params
    )
  }
  if (form.dbType === 'ORACLE') {
    if (!databaseName) return ''
    return appendQuestionParams(
      `jdbc:oracle:thin:@//${host}:${port}/${databaseName}`,
      params
    )
  }
  if (form.dbType === 'SQLSERVER') {
    let url = `jdbc:sqlserver://${host}:${port}`
    if (databaseName) url += `;databaseName=${databaseName}`
    if (params) url += `;${params.replace(/^[?;]/, '')}`
    return url
  }
  return ''
}

function appendQuestionParams(url, params) {
  if (!params) return url
  const normalized = params.replace(/^[?&]/, '')
  return `${url}${url.indexOf('?') >= 0 ? '&' : '?'}${normalized}`
}
