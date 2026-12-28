// 日志和计费共用规则版本筛选。手输编码只限定编码，不能据此推断规则 ID。
export function executionRuleSelection(query, rule, version = 'ALL') {
  const fixed = rule?.id && /^[1-9]\d*$/.test(String(version))
  const next = {
    ...query,
    ruleId: rule?.id ?? null,
    versionMode: fixed ? 'FIXED' : rule?.id && version === 'LATEST' ? 'LATEST' : 'ALL',
    ruleVersion: fixed ? Number(version) : null,
  }
  if ('ruleCode' in query || rule?.ruleCode != null) next.ruleCode = rule?.ruleCode ?? ''
  if ('ruleName' in query || rule?.ruleName != null) next.ruleName = rule?.ruleName ?? ''
  if ('revisionId' in query) next.revisionId = null
  return next
}
